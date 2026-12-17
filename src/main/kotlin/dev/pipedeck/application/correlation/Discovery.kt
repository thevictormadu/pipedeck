package dev.pipedeck.application.correlation

import dev.pipedeck.domain.model.CiResult
import dev.pipedeck.domain.model.GitResource
import dev.pipedeck.domain.model.PipelineKey
import dev.pipedeck.domain.model.RepoId
import dev.pipedeck.domain.model.RepoState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** A pipeline whose Git resource fetches one of this project's repositories (verified, not guessed). */
data class DiscoveredLink(
    val groupKey: String, val name: String, val team: String,
    val resource: String, val repo: RepoId, val rootPath: String, val branch: String,
)

enum class DiscoveryPhase { IDLE, CHECKING, SCANNING, DONE, CANCELLED }

data class DiscoveryState(
    val phase: DiscoveryPhase = DiscoveryPhase.IDLE,
    val repos: List<RepoId> = emptyList(),
    val done: Int = 0,
    val total: Int = 0,
    val found: List<DiscoveredLink> = emptyList(),
    val fullScanDone: Boolean = false,
) {
    val running: Boolean get() = phase == DiscoveryPhase.CHECKING || phase == DiscoveryPhase.SCANNING
}

/** Cheap first pass: pipelines whose name looks like a project repository's name (no Fly calls). */
object NameShortlist {
    private val BUILD_FILES = listOf(
        "build.gradle", "build.gradle.kts", "pom.xml", "package.json", "go.mod", "Cargo.toml", "pyproject.toml",
        "setup.py", "Dockerfile", "Makefile", "pipeline.yml", "ci",
    )
    private val GENERIC = setOf("build", "buildsrc", "gradle", "src", "docs", "doc", "test", "tests", "scripts", "tools", "shared", "common", "lib", "libs", "ci", "deploy", "config", "node_modules", "target", "out", "bin", "obj")

    private fun hasBuildFile(d: java.io.File) =
        BUILD_FILES.any { java.io.File(d, it).exists() } || d.listFiles { f -> f.name.endsWith(".csproj") }.orEmpty().isNotEmpty()

    /**
     * Top-level folders of a Git root that look like sub-projects: a build file in the folder or in one of its direct
     * child folders (sub-projects often hold nested modules), excluding hidden and generic names.
     */
    fun subprojects(root: java.io.File): List<String> =
        root.listFiles { f -> f.isDirectory && !f.name.startsWith(".") && f.name.lowercase() !in GENERIC }.orEmpty()
            .filter { d -> hasBuildFile(d) || d.listFiles { f -> f.isDirectory && !f.name.startsWith(".") }.orEmpty().any(::hasBuildFile) }
            .map { it.name }.sorted().take(50)

    private fun norm(s: String) = s.lowercase().filter { it.isLetterOrDigit() }

    /** 0 = unrelated; 2 = same name (optionally with the team as a prefix); 1 = one name contains the other. */
    fun score(repoName: String, team: String, pipeline: String): Int {
        val r = norm(repoName); val p = norm(pipeline); val t = norm(team)
        if (r.isEmpty() || p.isEmpty()) return 0
        return when {
            p == r || (t.isNotEmpty() && (t + p == r || p == t + r)) -> 2
            listOf(r, r.removePrefix(t)).distinct().any { n -> minOf(n.length, p.length) >= 6 && (n.contains(p) || p.contains(n)) } -> 1
            else -> 0
        }
    }

    /** [names]: repository names plus sub-project names (a monorepo often has one pipeline per sub-project). */
    fun shortlist(groups: Map<String, PipelineKey>, names: List<String>, limit: Int = 20): List<String> =
        groups.mapNotNull { (k, p) ->
            val s = names.maxOfOrNull { score(it, p.team, p.name) } ?: 0
            if (s > 0) Triple(k, s, p.name.length) else null
        }.sortedWith(compareBy({ -it.second }, { it.third })).take(limit).map { it.first }

    /**
     * The resource of [resources] that fetches a project repository, preferring one tracking a branch checked out
     * in the matching root. Null when none matches (forks and mirrors are different repositories).
     */
    fun verify(groupKey: String, key: PipelineKey, resources: List<GitResource>, roots: List<RepoState>, perInstanceBranch: Boolean): DiscoveredLink? {
        val matching = resources.filter { r -> r.repo != null && roots.any { r.repo in it.repoIds } }
        val best = matching.firstOrNull { r -> roots.any { r.repo in it.repoIds && it.branch != null && it.branch == r.branch } }
            ?: matching.minByOrNull { it.name } ?: return null
        val repo = best.repo!!
        val root = roots.filter { repo in it.repoIds }.singleOrNull()?.rootPath.orEmpty()
        return DiscoveredLink(groupKey, key.name, key.team, best.name, repo, root, if (perInstanceBranch) "" else best.branch.orEmpty())
    }
}

/**
 * Finds pipelines that build this project. The quick check verifies only name-shortlisted pipelines; the full scan
 * checks every remaining pipeline with low concurrency and can be cancelled. Nothing is linked here: results are
 * suggestions the user confirms.
 */
class ProjectDiscovery(
    private val scope: CoroutineScope,
    private val gitResources: suspend (PipelineKey) -> CiResult<List<GitResource>>,
    private val onChange: () -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    @Volatile var state = DiscoveryState(); private set
    private var job: Job? = null
    private val checked = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private var lastNotify = 0L

    /** One group = all instances of a pipeline; [perInstanceBranch] groups get no single branch. */
    data class Group(val key: PipelineKey, val perInstanceBranch: Boolean)

    @Synchronized fun reset() {
        job?.cancel(); job = null; checked.clear(); state = DiscoveryState(); onChange()
    }

    /** Runs once per scope, as soon as Git roots with remotes are known. */
    @Synchronized fun quick(groups: Map<String, Group>, roots: List<RepoState>, exclude: Set<String>, subprojects: List<String> = emptyList()) {
        if (state.phase != DiscoveryPhase.IDLE) return
        val repos = roots.flatMap { it.repoIds }.distinct().takeIf { it.isNotEmpty() } ?: return
        val names = (repos.map { it.path.substringAfterLast('/') } + subprojects).distinct()
        val keys = NameShortlist.shortlist(groups.mapValues { it.value.key }, names).filter { it !in exclude }
        run(DiscoveryPhase.CHECKING, keys, groups, roots, repos)
    }

    @Synchronized fun full(groups: Map<String, Group>, roots: List<RepoState>, exclude: Set<String>, fresh: Boolean = false) {
        if (state.running) return
        val repos = roots.flatMap { it.repoIds }.distinct().takeIf { it.isNotEmpty() } ?: return
        if (fresh) { checked.clear(); state = state.copy(found = emptyList()) }
        run(DiscoveryPhase.SCANNING, groups.keys.filter { it !in exclude && it !in checked }.sorted(), groups, roots, repos)
    }

    @Synchronized fun cancel() {
        if (!state.running) return
        job?.cancel()
        state = state.copy(phase = DiscoveryPhase.CANCELLED); onChange()
    }

    private fun run(phase: DiscoveryPhase, keys: List<String>, groups: Map<String, Group>, roots: List<RepoState>, repos: List<RepoId>) {
        state = state.copy(phase = phase, repos = repos, done = 0, total = keys.size)
        onChange()
        val limit = Semaphore(if (phase == DiscoveryPhase.SCANNING) 2 else 3)
        val me = scope.launch {
            val jobs = keys.map { k ->
                launch {
                    limit.withPermit {
                        val g = groups.getValue(k)
                        val r = try { gitResources(g.key) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
                        val res = when (r) { is CiResult.Success -> r.data; is CiResult.Partial -> r.data; else -> null }
                        if (res != null) checked += k
                        val hit = res?.let { NameShortlist.verify(k, g.key, it, roots, g.perInstanceBranch) }
                        progress(hit)
                    }
                }
            }
            jobs.forEach { it.join() }
            synchronized(this@ProjectDiscovery) {
                state = state.copy(phase = DiscoveryPhase.DONE, fullScanDone = state.fullScanDone || phase == DiscoveryPhase.SCANNING)
            }
            onChange()
        }
        job = me
    }

    private fun progress(hit: DiscoveredLink?) {
        val notify: Boolean
        synchronized(this) {
            if (!state.running) return
            state = state.copy(done = state.done + 1, found = if (hit == null || state.found.any { it.groupKey == hit.groupKey }) state.found else state.found + hit)
            val now = clock()
            notify = hit != null || now - lastNotify > 500
            if (notify) lastNotify = now
        }
        if (notify) onChange()
    }
}
