package dev.pipedeck.infrastructure.fake

import dev.pipedeck.domain.model.*
import dev.pipedeck.domain.ports.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import java.time.Duration
import java.time.Instant

/** Synthetic scenarios for tests (the demo data source was removed from settings, decision 78). */
enum class DemoScenario {
    NORMAL, SLOW_LOADING, EMPTY_TEAM, PARTIAL, OFFLINE_AFTER_FIRST, AUTH_EXPIRED, UNAUTHORIZED, CLI_MISSING, INCOMPATIBLE_CLI, LARGE,
}

/**
 * Synthetic provider for tests. All names, hosts and log text are invented; nothing here touches a
 * network or a real CI system.
 */
class FakeCiProvider(
    private val scenario: () -> DemoScenario = { DemoScenario.NORMAL },
    private val clock: () -> Instant = Instant::now,
    private val latencyMs: Long = 150,
) : CiProvider {
    override val displayName = "Demo (synthetic data)"
    override val capabilities = ProviderCapabilities(structuredSteps = true, stepLogAttribution = false, buildCommands = true)

    private class FakeBuild(
        val id: String,
        val number: Int,
        var status: BuildStatus,
        val start: Instant?,
        var end: Instant?,
        val rawStatus: String? = null,
    )

    private class FakeJob(val key: JobKey, val groups: List<String>, val builds: MutableList<FakeBuild>) {
        var paused = false
    }
    private class FakePipeline(val key: PipelineKey, var paused: Boolean, val jobs: List<FakeJob>) {
        /** Resource name to (type, check status, pinned version). */
        val resources = linkedMapOf("source" to Triple("git", BuildStatus.SUCCEEDED, null as String?))
    }

    private val lock = Any()
    private val pipelines = mutableListOf<FakePipeline>()
    private var large: List<FakePipeline>? = null
    private var ticks = 0
    private var lastScenario: DemoScenario? = null
    private var calls = 0
    private var nextId = 5000

    init {
        seed()
    }

    private fun key(name: String, vars: Map<String, JsonScalar> = emptyMap()) =
        PipelineKey("demo", SERVER, TEAM, "p-$name${vars.values.joinToString("") { "-" + it.json.trim('"') }}", name, vars)

    private fun build(n: Int, status: BuildStatus, agoMin: Long, durSec: Long = 150, raw: String? = null): FakeBuild {
        val start = clock().minus(Duration.ofMinutes(agoMin))
        val end = if (status.isActive) null else start.plusSeconds(durSec)
        return FakeBuild("b-${nextId++}", n, status, start, end, raw)
    }

    private fun job(p: PipelineKey, name: String, group: String?, vararg builds: FakeBuild) =
        FakeJob(JobKey(p, name), listOfNotNull(group), builds.toMutableList())

    private fun seed() {
        val pay = key("payment-service")
        pipelines += FakePipeline(pay, false, listOf(
            job(pay, "build", "CI", build(210, BuildStatus.SUCCEEDED, 41), build(209, BuildStatus.SUCCEEDED, 300)),
            job(pay, "unit-tests", "CI", build(318, BuildStatus.SUCCEEDED, 38), build(317, BuildStatus.SUCCEEDED, 290)),
            job(pay, "integration-tests", "CI",
                build(142, BuildStatus.FAILED, 35, 156), build(141, BuildStatus.SUCCEEDED, 280), build(140, BuildStatus.ERRORED, 600, 12),
                build(139, BuildStatus.ABORTED, 900, 40), build(138, BuildStatus.SUCCEEDED, 1300), build(2, BuildStatus.SUCCEEDED, 5000)),
            job(pay, "deploy", "CD", build(57, BuildStatus.SUCCEEDED, 600)),
        ))
        pipelines.last().resources["integration-db"] = Triple("docker-image", BuildStatus.ERRORED, null)
        val idn = key("identity-service")
        pipelines += FakePipeline(idn, false, listOf(
            job(idn, "build", "CI", build(412, BuildStatus.SUCCEEDED, 120)),
            job(idn, "deploy", "CD", build(203, BuildStatus.SUCCEEDED, 110)),
        ))
        val notif = key("notification-service")
        pipelines += FakePipeline(notif, false, listOf(
            job(notif, "build", "CI", build(95, BuildStatus.SUCCEEDED, 30)),
            job(notif, "deploy", "CD",
                build(88, BuildStatus.RUNNING, 3), build(87, BuildStatus.FAILED, 60, 90), build(86, BuildStatus.SUCCEEDED, 400)),
        ))
        for (vars in listOf(
            mapOf("env" to JsonScalar.Str("staging"), "shard" to JsonScalar.Num("1")),
            mapOf("env" to JsonScalar.Str("prod"), "shard" to JsonScalar.Str("1")),
        )) {
            val r = key("reports", vars)
            pipelines += FakePipeline(r, false, listOf(job(r, "generate", null, build(30, BuildStatus.SUCCEEDED, 55))))
        }
        // One instance per branch, so "My branch" has something to match in demo mode.
        listOf("main" to BuildStatus.SUCCEEDED, "feature/login" to BuildStatus.FAILED).forEachIndexed { i, (branch, st) ->
            val w = key("web-portal", mapOf("branch" to JsonScalar.Str(branch)))
            pipelines += FakePipeline(w, false, listOf(
                job(w, "build", "CI", build(64 + i, st, 15L + 70 * i, 95), build(63 + i, BuildStatus.SUCCEEDED, 400L + 70 * i)),
            ))
        }
        // An instance group: one pipeline definition set per phase / pull request / environment.
        fun phase(p: String, pr: Int? = null, env: String? = null) = buildMap<String, JsonScalar> {
            put("phase", JsonScalar.Str(p))
            pr?.let { put("pr", JsonScalar.Num(it.toString())) }
            env?.let { put("env", JsonScalar.Str(it)) }
        }
        data class Inst(val vars: Map<String, JsonScalar>, val status: BuildStatus, val ago: Long)
        listOf(
            Inst(phase("ci"), BuildStatus.SUCCEEDED, 50),
            Inst(phase("ci", pr = 40), BuildStatus.FAILED, 25),
            Inst(phase("ci", pr = 77), BuildStatus.SUCCEEDED, 180),
            Inst(phase("ci", pr = 79), BuildStatus.RUNNING, 2),
            Inst(phase("et"), BuildStatus.SUCCEEDED, 240),
            Inst(phase("cd", env = "prod"), BuildStatus.SUCCEEDED, 1440),
        ).forEach { (vars, st, ago) ->
            val k = key("checkout-api", vars)
            val jobs = if (vars["phase"] == JsonScalar.Str("cd")) {
                listOf(job(k, "deploy", null, build(31, st, ago), build(30, BuildStatus.SUCCEEDED, ago + 2000)))
            } else listOf(
                job(k, "build", null, build(12, BuildStatus.SUCCEEDED, ago + 5), build(11, BuildStatus.SUCCEEDED, ago + 900)),
                job(k, "tests", null, build(12, st, ago, 140), build(11, BuildStatus.FAILED, ago + 900, 120), build(10, BuildStatus.SUCCEEDED, ago + 1800)),
            )
            pipelines += FakePipeline(k, false, jobs).also { fp ->
                if (vars.containsKey("pr")) fp.resources["pull-request"] = Triple("pull-request", BuildStatus.SUCCEEDED, null)
            }
        }
        val legacy = key("legacy-batch")
        pipelines += FakePipeline(legacy, true, listOf(job(legacy, "nightly", null, build(900, BuildStatus.SUCCEEDED, 1500))))
        val fresh = key("new-pipeline")
        pipelines += FakePipeline(fresh, false, listOf(job(fresh, "first-job", null)))
        val export = key("data-export")
        pipelines += FakePipeline(export, false, listOf(job(export, "export", null, build(7, BuildStatus.UNKNOWN, 75, raw = "frobnicated"))))
    }

    // ---- simulated activity -------------------------------------------------------------------------------

    /** Advances the simulation one step: finishes a running build, or else starts a new one. Deterministic. */
    fun tick() = synchronized(lock) {
        ticks++
        val running = pipelines.flatMap { it.jobs }.firstOrNull { j -> j.builds.firstOrNull()?.status?.isActive == true }
        if (running != null) {
            val b = running.builds.first()
            b.status = if (ticks % 2 == 0) BuildStatus.FAILED else BuildStatus.SUCCEEDED
            b.end = clock()
        } else {
            val target = pipelines.first { it.key.name == "identity-service" }.jobs.last()
            target.builds.add(0, FakeBuild("b-${nextId++}", (target.builds.first().number + 1), BuildStatus.RUNNING, clock(), null))
        }
    }

    // ---- CiProvider ----------------------------------------------------------------------------------------

    private suspend fun gate(): CiResult.Failure<Nothing>? {
        val sc = scenario()
        val first = synchronized(lock) {
            if (sc != lastScenario) {
                lastScenario = sc; calls = 0; large = null
            }
            calls++ == 0
        }
        delay(if (sc == DemoScenario.SLOW_LOADING) 3_000 else latencyMs)
        return when (sc) {
            DemoScenario.CLI_MISSING -> CiResult.Failure(FailureReason.CLI_MISSING, "The Fly executable was not found. Demo scenario.")
            DemoScenario.INCOMPATIBLE_CLI -> CiResult.Failure(FailureReason.INCOMPATIBLE_CLI, "Fly 0.0.1 does not support JSON output. Demo scenario.")
            DemoScenario.AUTH_EXPIRED -> CiResult.Failure(FailureReason.AUTH_EXPIRED, "Your session has expired. Demo scenario.", hint = "fly -t demo login")
            DemoScenario.UNAUTHORIZED -> CiResult.Failure(FailureReason.UNAUTHORIZED, "You do not have access to this team. Demo scenario.")
            DemoScenario.OFFLINE_AFTER_FIRST -> if (first) null else CiResult.Failure(FailureReason.OFFLINE, "Could not reach the server. Demo scenario.")
            else -> null
        }
    }

    override suspend fun pipelines(): CiResult<List<PipelineSnapshot>> {
        gate()?.let { return it }
        val sc = scenario()
        val now = clock()
        val list = synchronized(lock) {
            val base = pipelines.toList()
            when (sc) {
                DemoScenario.EMPTY_TEAM -> emptyList()
                DemoScenario.LARGE -> base + (large ?: buildLarge().also { large = it })
                else -> base
            }
        }
        val snaps = list.mapIndexed { i, p -> snapshot(p, now, sc == DemoScenario.PARTIAL).copy(position = i) }
        return if (sc == DemoScenario.PARTIAL) {
            CiResult.Partial(snaps, listOf("Job metadata for some pipelines could not be read (demo scenario)."), now)
        } else CiResult.Success(snaps, now)
    }

    private fun buildLarge(): List<FakePipeline> = (1..1000).map { i ->
        val k = key("svc-%04d".format(i))
        val st = when (i % 7) { 0 -> BuildStatus.FAILED; 3 -> BuildStatus.RUNNING; else -> BuildStatus.SUCCEEDED }
        FakePipeline(k, i % 50 == 0, listOf(
            job(k, "build", "CI", build(10 + i % 5, BuildStatus.SUCCEEDED, 100L + i % 300)),
            job(k, "deploy", "CD", build(4, st, 20L + i % 90)),
        ))
    }

    private fun snapshot(p: FakePipeline, now: Instant, partial: Boolean): PipelineSnapshot {
        val degrade = partial && p.key.name == "identity-service"
        val jobs = p.jobs.map { j ->
            val latest = if (degrade && j.key.name == "deploy") null else j.builds.firstOrNull()
            val completed = if (degrade && j.key.name == "deploy") null else j.builds.firstOrNull { it.status.isCompleted }
            JobSnapshot(j.key, j.groups, latest?.let { summary(j.key, it, now) }, completed?.let { summary(j.key, it, now) },
                paused = j.paused, inputs = inputsOf(p, j))
        }
        return PipelineSnapshot(p.key, p.paused, false, jobs, jobsComplete = !degrade, observedAt = now)
    }

    private fun summary(job: JobKey, b: FakeBuild, now: Instant) = BuildSummary(
        BuildKey(job, b.id, b.number.toString()), b.status, b.start, b.end, now,
        revision = "demo" + (1000 + b.number), rawStatus = b.rawStatus,
    )

    override suspend fun gitResources(pipeline: PipelineKey): CiResult<List<GitResource>> {
        gate()?.let { return it }
        return CiResult.Success(listOf(
            GitResource("ci-tasks", RepoId("git.example.com", "acme/ci-tasks"), "main"),
            GitResource("source", RepoId("git.example.com", "acme/${pipeline.name}"), "main"),
        ), clock())
    }

    override suspend fun resourceVersions(pipeline: PipelineKey, resource: String, limit: Int): CiResult<List<ResourceVersion>> {
        gate()?.let { return it }
        val repo = gitResources(pipeline).let { (it as? CiResult.Success)?.data?.firstOrNull { r -> r.name == resource } }
            ?: return CiResult.Failure(FailureReason.UNKNOWN, "Resource $resource not found")
        val now = clock()
        return CiResult.Success((0 until limit.coerceAtMost(20)).map { i ->
            val sha = "%040x".format(java.math.BigInteger.valueOf(((pipeline.name + resource).hashCode().toLong() and 0xffffff) * 1000 + i))
            ResourceVersion(sha, repo.branch, now.minus(java.time.Duration.ofHours(3L * i + 1)), repo.repo)
        }, now)
    }

    override suspend fun builds(job: JobKey, limit: Int): CiResult<List<BuildSummary>> {
        gate()?.let { return it }
        val now = clock()
        val found = synchronized(lock) {
            (pipelines + (large ?: emptyList())).flatMap { it.jobs }.firstOrNull { it.key == job }?.builds?.take(limit)?.toList()
        } ?: return CiResult.Failure(FailureReason.UNKNOWN, "Job no longer exists")
        return CiResult.Success(found.map { summary(job, it, now) }, now)
    }

    private fun inputsOf(p: FakePipeline, j: FakeJob) =
        p.resources.keys.filter { it == "source" || j.key.name == "integration-tests" }.map {
            JobInput(it, it, true, if (it == "source" && p.key.name == "payment-service") FAKE_PASSED[j.key.name].orEmpty() else emptyList())
        }

    override suspend fun resources(pipeline: PipelineKey): CiResult<List<ResourceSnapshot>> {
        gate()?.let { return it }
        val now = clock()
        val p = synchronized(lock) { pipelines.firstOrNull { it.key == pipeline } } ?: return CiResult.Failure(FailureReason.UNKNOWN, "Pipeline no longer exists")
        return CiResult.Success(synchronized(lock) {
            p.resources.entries.mapIndexed { i, (name, v) ->
                ResourceSnapshot(pipeline, name, v.first, now.minusSeconds(60L * (i + 1)), ResourceSnapshot.CheckBuild("c-$name", v.second, now.minusSeconds(60L * (i + 1))),
                    v.third?.let { mapOf("ref" to it) })
            }
        }, now)
    }

    override suspend fun versions(pipeline: PipelineKey, resource: String, limit: Int): CiResult<List<ResourceVersionInfo>> {
        gate()?.let { return it }
        if (resource == "pull-request") {
            val n = pipeline.instanceVars["pr"]?.display ?: "1"
            val title = mapOf("40" to "Retry payment capture on timeout", "77" to "Bump checkout SDK to 4.2", "79" to "Add basket expiry banner")[n] ?: "Demo change"
            return CiResult.Success(listOf(ResourceVersionInfo("1", mapOf("pr" to n, "commit" to "%040x".format(n.toLong() * 0x2222222L)),
                mapOf("title" to title, "url" to "https://git.example.invalid/demo/checkout-api/pull/$n", "head_name" to "feature/pr-$n", "author" to "Demo Author"), true)), clock())
        }
        return CiResult.Success((1..minOf(limit, 5)).map { n ->
            val sha = "%040x".format(n * 0x1111111L)
            ResourceVersionInfo("$n", mapOf("ref" to sha), mapOf("message" to "Demo commit $n", "author" to "Demo Author"), true)
        }, clock())
    }

    /** Every build used one demo commit of `source`, derived from its id. */
    override suspend fun buildCommits(build: BuildKey, jobInputs: List<JobInput>, linkedResource: String?): CiResult<List<BuildCommit>> {
        gate()?.let { return it }
        val sha = java.security.MessageDigest.getInstance("SHA-1").digest(build.stableId.toByteArray()).joinToString("") { "%02x".format(it) }
        return CiResult.Success(listOf(BuildCommit("source", "source", sha, null, "Demo Author", clock(),
            "Fix flaky retry in ${build.job.name}\n\nDetails", "https://git.example.invalid/demo/commit/$sha")), clock())
    }

    /** Simulated: a trigger or rerun adds a pending build (demo numbering), an abort marks the build aborted. */
    override suspend fun run(command: dev.pipedeck.domain.ports.CiCommand): CiResult<String> {
        gate()?.let { return it }
        if (command is PipelineCommand) return synchronized(lock) {
            val p = pipelines.firstOrNull { it.key == command.pipeline } ?: return CiResult.Failure(FailureReason.UNKNOWN, "Pipeline no longer exists")
            val text = when (command) {
                is PipelineCommand.SetPipelinePaused -> { p.paused = command.paused; if (command.paused) "Demo: pipeline paused" else "Demo: pipeline unpaused" }
                is PipelineCommand.SetJobPaused -> { p.jobs.first { it.key == command.job }.paused = command.paused; "Demo: job ${if (command.paused) "paused" else "unpaused"}" }
                is PipelineCommand.CheckResource -> { p.resources[command.resource]?.let { p.resources[command.resource] = it.copy(second = BuildStatus.SUCCEEDED) }; "Demo: check succeeded" }
                is PipelineCommand.Pin -> { p.resources[command.resource]?.let { p.resources[command.resource] = it.copy(third = command.versionValue) }; "Demo: pinned ${command.label}" }
                is PipelineCommand.Unpin -> { p.resources[command.resource]?.let { p.resources[command.resource] = it.copy(third = null) }; "Demo: unpinned" }
            }
            CiResult.Success(text, clock())
        }
        if (command !is BuildCommand) return CiResult.Failure(FailureReason.UNKNOWN, "Not simulated")
        val now = clock()
        val text = synchronized(lock) {
            val j = (pipelines + (large ?: emptyList())).flatMap { it.jobs }.firstOrNull { it.key == command.job }
                ?: return CiResult.Failure(FailureReason.UNKNOWN, "Job no longer exists")
            when (command) {
                is BuildCommand.Abort -> {
                    val b = j.builds.firstOrNull { it.id == command.build.id } ?: return CiResult.Failure(FailureReason.UNKNOWN, "Build no longer exists")
                    if (!b.status.isActive) return CiResult.Failure(FailureReason.UNKNOWN, "#${b.number} has already finished.")
                    b.status = BuildStatus.ABORTED; b.end = now
                    "Demo: aborted #${b.number}"
                }
                else -> {
                    val n = (j.builds.firstOrNull()?.number ?: 0) + 1
                    j.builds.add(0, FakeBuild("b-${nextId++}", n, BuildStatus.PENDING, now, null))
                    "Demo: started #$n"
                }
            }
        }
        return CiResult.Success(text, now)
    }

    private fun find(build: BuildKey): Pair<FakeJob, FakeBuild>? = synchronized(lock) {
        val j = (pipelines + (large ?: emptyList())).flatMap { it.jobs }.firstOrNull { it.key == build.job } ?: return null
        val b = j.builds.firstOrNull { it.id == build.id } ?: return null
        j to b
    }

    override suspend fun steps(build: BuildKey): StepsResult {
        delay(latencyMs)
        val (job, b) = find(build) ?: return StepsResult.Unavailable("Build not found")
        if (job.key.pipeline.name == "data-export") return StepsResult.Unavailable("The build plan for this build is not available")
        return StepsResult.Available(plan(job, b), clock())
    }

    private fun plan(job: FakeJob, b: FakeBuild): List<StepSnapshot> {
        val t0 = b.start
        fun s(id: String, name: String, type: String, st: StepStatus, kids: List<StepSnapshot> = emptyList(), attempt: Int? = null, secs: Long = 20) =
            StepSnapshot(id, name, type, st, kids, t0, if (st == StepStatus.RUNNING || st == StepStatus.PENDING || st == StepStatus.SKIPPED || t0 == null) null else t0.plusSeconds(secs), attempt)
        val ok = StepStatus.SUCCEEDED
        return when (b.status) {
            BuildStatus.UNKNOWN -> listOf(s("1", "unrecognised step", "task", StepStatus.UNKNOWN))
            BuildStatus.SUCCEEDED -> listOf(
                s("1", "fetch-source", "get", ok),
                s("2", "checks", "in_parallel", ok, listOf(s("2.1", "lint", "task", ok), s("2.2", "unit-tests", "task", ok))),
                s("3", "run-${job.key.name}", "task", ok, secs = 70),
                s("4", "publish-results", "put", ok),
            )
            BuildStatus.RUNNING, BuildStatus.PENDING -> listOf(
                s("1", "fetch-source", "get", ok),
                s("2", "checks", "in_parallel", ok, listOf(s("2.1", "lint", "task", ok), s("2.2", "unit-tests", "task", ok))),
                s("3", "run-${job.key.name}", "task", if (b.status == BuildStatus.RUNNING) StepStatus.RUNNING else StepStatus.PENDING),
                s("4", "publish-results", "put", StepStatus.PENDING),
            )
            else -> {
                val bad = when (b.status) { BuildStatus.FAILED -> StepStatus.FAILED; BuildStatus.ERRORED -> StepStatus.ERRORED; else -> StepStatus.ABORTED }
                val hook = if (b.status == BuildStatus.ABORTED) emptyList() else listOf(s("3.h", "notify-team", "put", ok, secs = 3))
                listOf(
                    s("1", "fetch-source", "get", ok),
                    s("2", "provision", "in_parallel", bad, listOf(
                        s("2.1", "provision-database", "task", ok),
                        s("2.2", "run-${job.key.name}", "task", bad, attempt = if (bad == StepStatus.FAILED) 3 else null),
                        s("2.3", "collect-coverage", "task", StepStatus.ABORTED),
                    )),
                    s("3", "on_failure", "on_failure", ok, hook),
                    s("4", "publish-results", "put", StepStatus.SKIPPED),
                )
            }
        }
    }

    private val droppedOnce = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    override fun logs(build: BuildKey, timestamps: Boolean): LogStreamInfo {
        val found = find(build)
        if (found == null) return LogStreamInfo(LogMode.HISTORICAL, flow { emit(LogEvent.Unavailable("Build not found")) })
        val (job, b) = found
        if (b.number <= 2) {
            return LogStreamInfo(LogMode.HISTORICAL, flow { emit(LogEvent.Unavailable("Logs for this build were removed by the server's retention policy.")) })
        }
        val lines = logLines(job, b)
        if (b.status.isActive) {
            // Drops the first connection only, so the demo shows an automatic reconnect.
            val disconnects = job.key.pipeline.name == "notification-service" && droppedOnce.add(build.stableId)
            return LogStreamInfo(LogMode.LIVE, flow {
                for ((i, line) in lines.withIndex()) {
                    emit(LogEvent.Chunk(line + "\n")); delay(250)
                    if (disconnects && i == 7) { emit(LogEvent.Disconnected("Connection to the build event stream was lost (simulated).")); return@flow }
                }
                var n = 0
                while (synchronized(lock) { b.status.isActive } && n < 400) {
                    emit(LogEvent.Chunk("${clock()} still working (heartbeat ${++n})\n")); delay(1_500)
                }
                emit(LogEvent.Completed)
            })
        }
        val text = lines.joinToString("\n", postfix = "\n")
        return LogStreamInfo(LogMode.HISTORICAL, flow {
            // Deliberately split at arbitrary positions to exercise partial-line handling.
            text.chunked(61).forEach { emit(LogEvent.Chunk(it)); delay(2) }
            emit(LogEvent.Completed)
        })
    }

    private fun logLines(job: FakeJob, b: FakeBuild): List<String> {
        val esc = "\u001B"
        val head = listOf(
            "${esc}[1m== ${job.key.pipeline.displayName} / ${job.key.name} #${b.number} ==${esc}[0m",
            "fetching source revision demo${1000 + b.number}",
            "restoring dependencies...",
            "${esc}[32mBuild succeeded${esc}[0m ${esc}]8;;http://example.invalid/click${esc}\\(untrusted link text)${esc}]8;;${esc}\\",
            "running ${job.key.name}",
        ) + (1..20).map { "step $it of 20 ok" }
        return head + when (b.status) {
            BuildStatus.FAILED -> listOf(
                "${esc}[31mTest Run Failed.${esc}[0m",
                "System.Net.Sockets.SocketException: Connection refused (db.example.invalid:5432)",
                "   at PaymentService.Tests.Integration.OrderRepositoryTests.Saves_order() in OrderRepositoryTests.cs:line 42",
                "Failed: 1, Passed: 87",
            )
            BuildStatus.ERRORED -> listOf("error: task image could not be retrieved (simulated)")
            BuildStatus.ABORTED -> listOf("build aborted by a user (simulated)")
            BuildStatus.SUCCEEDED -> listOf("all checks passed", "done")
            else -> emptyList()
        }
    }

    companion object {
        /** payment-service: unit and integration tests both follow build, deploy follows both. */
        private val FAKE_PASSED = mapOf("unit-tests" to listOf("build"), "integration-tests" to listOf("build"), "deploy" to listOf("unit-tests", "integration-tests"))
        const val SERVER = "demo-server-1"
        const val TEAM = "demo-team"
        val DEFAULT_SUBSCRIPTIONS = listOf("payment-service", "notification-service")
    }
}
