# PipeDeck — JetBrains CI/CD monitoring and troubleshooting plugin

**Implementation specification and handover for GitHub Copilot / coding agents**  
Revision: 1.0 · 17 December 2026  
Working product name: PipeDeck (not trademark or Marketplace availability checked)  
Primary target: JetBrains Rider; subsequently IntelliJ IDEA, WebStorm and other compatible IntelliJ-platform IDEs.

---

## 0. Instructions for the coding agent

You are the implementation agent for an original JetBrains plugin called PipeDeck. Treat this specification as the product and technical source of truth. The owner is a .NET/React software engineer who uses Concourse CI, Fly CLI, Kubernetes and Git daily. The goal is an IDE-native monitoring experience, not a web dashboard embedded in the IDE.

**Read this entire document before generating code.** Do not try to implement every phase in one response or one commit.

### Execution contract

1. Inspect the current repository, available IDE build, OS, installed JDK, Gradle, Fly CLI, Concourse server version and kubectl version as appropriate. If work is not already in a Git repository, propose a clean project before initialising it.
2. Check official SDK documentation and actual CLI help/version outputs. Do not assume that a command option or undocumented API endpoint exists on the installed version. Record confirmed capabilities, tested versions and limitations in `docs/compatibility.md`.
3. Create `docs/progress.md` with tasks, statuses, test commands/results, blockers and decisions. Update it after each phase. Record deviations from this document in `docs/decisions.md`.
4. Build in vertical slices: runnable skeleton → mock data UI → live CLI adapter → real monitoring → editor logs → structured step inspection → later features.
5. Before moving to the next slice, run the build/tests, open the sandbox IDE when possible, inspect the actual interaction and satisfy the acceptance criteria. Do not claim a feature works just because it compiles.
6. Prefer stable, public IntelliJ Platform APIs, idiomatic Kotlin, cancellable coroutines, native JetBrains UI and small testable components. Avoid unnecessary frameworks and abstraction layers.
7. Keep the first release read-only. No commands that mutate the CI system or Kubernetes cluster, no secrets harvesting, no automatic login or changes to credentials.
8. Never copy corporate source code, configuration, endpoints, tokens, logs or credentials into public repos, test fixtures, screenshots, external AI prompts or telemetry. Use synthetic examples and an approved local/private test environment. Confirm corporate policy and approval before testing, publishing or transmitting anything from a work computer/network.
9. Ask the owner only about consequential unknowns: preferred verified compatibility range, whether an internal repo/publishing path is approved, or a capability that cannot safely be discovered. Make reasonable reversible implementation choices, document them and keep moving.
10. Every milestone should leave the plugin in a buildable state. Don't add placeholder buttons to production UI; hide unavailable actions or explain their disabled state.

### Suggested starting prompt

> Read the full PipeDeck implementation specification in docs/pipedeck-implementation-plan.md. Implement Phase 0 and Phase 1A only, following its execution contract. Inspect my environment and verify the IntelliJ/Rider SDK compatibility before selecting dependencies. Build a native tool window with mock data, inbox navigation and closable pipeline-detail tabs within the same tool window. Do not connect to production systems or implement AI, mutations or Kubernetes yet. Create progress, compatibility and decision documents; run the relevant tests/build and tell me exactly how to run the sandbox IDE. Do not say you implemented or tested anything you have not actually verified.

After review, prompt the agent to implement the next unchecked milestone from the same document, not a rewrite.

---

## 1. Product vision

**Tagline:** From commit to deployment, without leaving your IDE.

A developer should be able to push code, discover the relevant CI run, inspect job and step status, stream logs and assess deployment health without repeatedly opening Concourse or switching to a terminal or Kubernetes dashboard.

The product serves three questions:

1. Did my changes build and deploy successfully?
2. If something failed, where and why?
3. Is the deployed service healthy?

### Problem and opportunity

Concourse's pipeline authoring UI and CLI are valuable but not designed around the current IDE project and Git context. Existing Concourse IDE support has historically focused on YAML validation and inspections (see references). Existing Kubernetes tooling solves broader cluster management. PipeDeck's differentiation is connecting the developer's commit, CI activity, exact failing job/step and selected deployed workload within one workflow.

Market size for Concourse is narrower than mainstream CI providers. Validate actual demand with a few Concourse developers rather than taking the need or absence of competitors for granted.

### Personas and jobs to be done

- **Application developer:** After pushing, immediately find the associated build, see why it failed, then jump back to the local source.
- **Developer on a multi-service team:** Monitor relevant pipelines across selected team targets, pin frequently used ones, avoid unrelated failures.
- **On-call developer (later):** Inspect deployment readiness, pod events, previous logs and failed build context without switching tools.
- **Enterprise developer:** Reuse existing approved CLI authentication and permissions; do not introduce external infrastructure.

### Product principles

- Native, fast, keyboard-friendly, accessible, compact, theme-aware UI.
- Context-aware defaults; configurable team scope rather than noisy global feed.
- Read-only and local-first by default; credentials stay where the CLIs manage them.
- Precise terminology and honest status; unknown means unknown.
- Progressive disclosure: show what needs attention first, details on demand.
- Separate CI execution status from runtime deployment health.
- No additional accounts, backend, AI subscription or cloud service required for the core product.

### Non-goals

Not a Concourse web clone; not a replacement for pipeline authoring; not a full Kubernetes dashboard; not an infrastructure provisioning tool. No YAML editing, secrets browsing, exec shell, port-forward, pod deletion, scaling, rollout restarts, arbitrary command execution, automatic fixes or public AI analysis in v1. No GitHub Actions/Jenkins/Azure DevOps providers in the first release.

---

## 2. Terminology and capability model

Concourse does not define a universal linear set of stages or phases.

| Term | Meaning |
|---|---|
| Target | Local Fly alias identifying a Concourse URL/team/login context. May alias the same server/team as another target. |
| Team | Concourse authorization boundary and pipeline ownership scope. |
| Pipeline | Configured jobs/resources, possibly paused or archived; a pipeline can be instanced. |
| Pipeline instance | Name plus instance variables; distinct from other instances with the same name. |
| Job group | Optional presentation grouping of jobs, not an execution stage or sequential guarantee. |
| Job | A node in a pipeline's dependency flow. |
| Build | A concrete execution of a job, with ID, display number, status and timestamps. |
| Step | A concrete action in a build plan (get, task, put, set_pipeline, etc.), including nested/parallel/control-flow/hook steps. |
| Resource | Input/output and external version tracking, including Git revisions, images and artifacts. |
| Kubernetes context | Cluster + identity/user + optional default namespace from kubeconfig. |
| Namespace | Kubernetes resource scope; NOT a Concourse team or pipeline instance. |
| Workload | Deployed entity, initially Kubernetes Deployment; selected by explicit binding. |
| Deployment health | Observed readiness/conditions/rollout state of associated workload; independent of CI success. |

Represent identities explicitly; never infer an environment from a target or namespace without user confirmation. Instanced pipeline names must be handled losslessly. Use server-provided stable IDs when available.

Feature capabilities depend on Fly/server version and authorization. Provide independently discoverable capabilities (pipeline listing, job/build metadata, structured step events, raw build logs, resource version evidence). A missing capability must degrade gracefully and must not masquerade as supported.

---

## 3. User experience and information architecture (mandatory)

### 3.1 Primary navigation — revised requirement

**Selecting a pipeline/inbox item opens or focuses a closable pipeline detail tab IN THE SAME PIPEDECK TOOL WINDOW. It must NOT open a pipeline details editor tab in the main IDE editor area.**

The tool window is dockable, resizable and theme-aware. Its persistent Home content contains Inbox, Pipelines, Favourites and (after Kubernetes support) Workloads subviews. Additional closable content tabs represent selected pipelines. The Home tab cannot be closed. The user can switch back to Home and preserve their selected filters, scroll and search.

- Clicking an inbox item with a specific job/build opens the pipeline tab and selects that exact job/build (and its failed step if known).
- Clicking a pipeline in the directory opens its detail tab, showing job groups and recent builds.
- Repeatedly opening the same pipeline focuses the existing detail tab; do not spawn duplicates. Selecting a different run for that pipeline updates selection inside its tab. Optional separate comparison tab is later.
- Right-click a pipeline or use an explicit action to open/focus details. Normal selection should be single-click, not double-click required.
- Only logs, event timelines and diagnostic documents open in the main IDE editor area as dedicated read-only tabs. Clicking a step should not automatically move focus out of the tool window; require explicit View Logs action or double click on an accessible log action.
- Preserve code tabs, splits and project layout. Opening logs may focus the editor by default; returning to PipeDeck should restore selection.

Illustrative layout (synthetic data):

```
JETBRAINS IDE
┌──────────── PIPEDECK TOOL WINDOW ──────────┬────────────── MAIN EDITOR ───────────────┐
│ [Home] [payment-service ×] [identity ×]  │ [PaymentService.cs] [Tests #142 Logs ×] │
│                                          │                                        │
│ Home → Inbox | Pipelines | Favourites     │  Integration tests · #142             │
│ Target: Engineering ▾     ↻  ⚙            │  LIVE ●  Search: ____  Follow ▣        │
│ Filter: My project • Failed • All env     │                                        │
│  ✗ payment-service  Tests #142            │  14:21:30 Restoring dependencies...   │
│  ◉ notification-service Deploy #87       │  14:21:32 Build succeeded              │
│  ✓ identity-service Deploy #203          │  14:21:33 Running tests                │
│                                          │  14:21:38 Connection refused           │
│ [Click payment-service]                  │  ...                                   │
│                                          │                                        │
│ Pipeline details tab (same tool window)  │  Main editor does NOT open for          │
│ payment-service        ✗ Failed          │  selecting a pipeline or job.          │
│ Group: CI ▾    Job: integration-tests ▾  │                                        │
│ Build #142 ▾     Duration 02m36s         │  Opens when user presses View logs,     │
│ ▶ Fetch source           ✓               │  Pod logs or Events.                   │
│ ▶ Restore deps           ✓               │                                        │
│ ▶ Run tests              ✗               │                                        │
│ [View logs] [Build history]              │                                        │
└──────────────────────────────────────────┴────────────────────────────────────────┘
```

Support narrow panes (~280–360 logical px), normal (~400–550) and wide layout. In narrow layouts, stack metadata and keep actions in compact toolbar or overflow; never require horizontal scrolling for normal use. The graph view is optional, not mandatory.

### 3.2 First run and connection management

- Tool Window: **PipeDeck**, icon using a distinct original workflow/pipeline motif, light/dark variants.
- Detect Fly by configured executable path or trusted environment PATH. GUI IDE PATH may differ from terminal PATH. Display resolved executable path and version. Allow a file picker/validated executable path override; avoid downloading binaries automatically.
- Read configured Fly targets using the CLI, initially without logging in. Show alias, URL, team where exposed and auth state. If no targets, show concise setup instructions and a copyable `fly login` example with placeholders. User performs auth using their already approved procedure.
- Default selection: prompt once if multiple targets; only selected targets are monitored. Display target switch/filter and connection health. Distinguish expired auth, offline, unauthorized, incompatible Fly, missing CLI, target no longer exists, and valid empty team.
- Reuse existing Fly authentication, never scrape/show/store auth tokens or read arbitrary credential files as a shortcut. If a future API adapter requires auth unavailable via documented/approved mechanisms, keep it disabled and document the blocker.
- Refresh, Settings, Open target in browser (validated URL), Pause monitoring. Show last successful refresh and stale data indicator. Do not present cached data as fresh.

Configuration:
- Application-level executable paths, general defaults and supported target aliases.
- Project-level favourites, Git bindings, workload bindings and saved filters (or personal workspace state if these are developer-specific).
- Persist only non-secret settings; avoid serializing raw CLI output, pipeline configs or logs. Prefer non-roaming personal storage for local/internal environment metadata.

### 3.3 Home: Inbox

The default screen is an actionable activity feed, distinct from the full pipeline directory.

Each row communicates:
- Status icon + pipeline name; team/instance disambiguation where needed.
- Job/event type and build number if known.
- Relative changed time; precise timestamp tooltip; unread dot.
- Optional environment and matching current project indicator only where supported.
- For failure, concise actual failed job/step or clear "step details unavailable" rather than invented diagnosis.
- Favourites/subscription context actions (one-click pin from directory). No repetitive labels or decorative badges.

Activity types:
- Build started/running, succeeded, failed, errored, aborted; paused/unpaused pipeline state changes if supported; recovered job (a failed latest build followed by confirmed success); deployment unhealthy/recovered later.
- One activity record per known build identity updated over lifecycle, not a duplicate for every poll. Track unread status by meaningful transition.
- Group repeated related failures sensibly; preserve ability to see exact build identity. "Mark all read" applies to currently shown scope or clearly states global behavior; unread is user attention, not CI status.
- Initial sync creates a baseline. Do not issue a notification storm for historic builds, optionally show recent historical entries already read.
- Entries ordered by actual change timestamp descending; stable tie-break by identity. For unavailable timestamps use observed time and label it as such.
- Actions: view details, view build logs, open in Concourse if URL can be generated/validated, mark read/unread, subscribe/unsubscribe, favourite/unfavourite.
- No destructive controls in v1.

Filters:
- Search pipeline/job names (case-insensitive, debounce).
- Target/team.
- Pipeline instance vars (only non-secret, permitted values that are available).
- Status (running, pending, succeeded, failed, errored, aborted, paused, unknown, etc.).
- My Project / All watched pipelines.
- My branch/commit only if correlation verified.
- All environments/namespace via explicit workload binding; unmapped values use "Not mapped".
- Favourites, subscribed, unread, recent time range.
- Clear/reset filters, visible active filter chips, meaningful empty/no-match messaging.
- No hidden filter traps: display active filters and result count. Default focus on current project if confidently mapped, otherwise subscribed items/all selected team scope.

### 3.4 Home: All pipelines and Favourites

- List all pipelines visible to the authenticated selected target/team, not all company pipelines by bypassing permissions.
- Multi-target aggregation only for explicitly selected targets; avoid duplicates where canonical server/team/id matches, preserve per-target access constraints.
- Group by target/team, pipeline group/instance where appropriate, optionally environment binding.
- Each pipeline row shows summarized status, latest relevant job/build time, paused flag, active build count if observed, connection freshness, pin control.
- Select to open existing/new closable pipeline detail within same tool window.
- Favourites are user-pinned pipeline identities. They are independent of subscriptions (default suggestion: subscribing on favourite is an explicit configurable preference). Preserve on restart and handle vanished pipelines without silently remapping.
- Virtualize or efficiently render long lists; use server-supported pagination where necessary, not one expensive request per every job every poll.
- Support keyboard navigation and search, enter to open, visible focus, native context menus, status not communicated by color alone.

### 3.5 Pipeline-detail tool-window tab

Header: breadcrumb target/team/pipeline instance, aggregate status, last refresh, pin, open in browser, refresh.

Tab body:
1. Overview with job groups and jobs. Native list/tree first; optional compact dependency graph later. Respect parallel dependencies; do not invent linear stages. Group "ungrouped" jobs only for presentation.
2. Select a job to show its latest build, active build indicators, recent history selector and status/timing.
3. Build history: list/pagination using reasonable limits; exact build number, status, start/end/duration/time zone; select historical build without it being replaced by next poll.
4. Step tree for selected build: nested handlers, parallel groups, steps, status, duration, failure marker, retry attempt where supported; unknown/pending status clearly labelled. A user should be able to jump to the first failed step. Never flatten parallel steps into a fake timeline.
5. Optional resource versions section: inputs/outputs, Git revision and image digest where known; do not display credentials or pipeline config secrets.
6. Workload binding / deployment preview (later) collapsed if no binding. If multiple deployments, show choice by context/namespace/name.
7. Actions: View logs (exact build), View step logs (only if structured step log attribution is supported), Build history, Copy safe ID, Open in Concourse. No mutation actions for MVP.

Status visibility: fetch enough to accurately distinguish job state and specific build state. A job with a new active build and a prior failure should show running plus previous failure, not obscure failure or claim passed. Paused pipelines preserve latest build outcomes. Use labels/icons and accessible tooltips.

### 3.6 Main editor: log experience

Open a purpose-built, read-only editor tab with native console/log rendering. The console is NOT an interactive shell. Tab identity is stable and explicit:
- CI: target/server, team, pipeline instance, job, build ID/number, optional step ID if exact attribution supported.
- Kubernetes: context, namespace, pod UID/name, container, previous/current mode.
- Event timeline: context, namespace, workload/pod identity.

Reuse a tab for the same stream; no duplicate CLI subprocess merely because user opens twice. Different exact builds can have separate tabs. Human-readable titles like "integration-tests #142 · Logs" with full scope in tooltip/header. Never silently follow a different build when latest changes.

Toolbar:
- Scope, exact build/pod, live/replaying/historical/disconnected/completed label, timestamps.
- Search (text, case, regex with safe limits), next/previous match and error.
- Auto-scroll toggle; scrolling away should not forcibly jump the user to bottom. Show "new lines" affordance.
- Pause/resume **display following**; separate Stop stream action. Clearly explain that Stop stream stops local observation, not the CI build/pod.
- Copy selected lines, clear displayed buffer (not remote logs), explicit local save/export (user picks approved path), show stream status.
- Optional wrap, monospace font, ANSI rendering via supported APIs; safe hyperlink handling and clickable source stack trace lines when filename/path resolves unambiguously to current project. Treat log text as untrusted.
- Error labels based on known structured state or obvious text, not claiming root cause.
- Historical build logs use archived logs; running build logs follow as they arrive. If server removed old logs, show unavailable state, no invented output.
- Bound memory, line length, retained lines and concurrent streams. Batch updates off the EDT and append on EDT efficiently; indicate truncation.
- Closed tab stops its local process/subscription (or keep pinned only with explicit option later). Closing plugin/project cancels processes and subscriptions. No orphan CLI processes.

### 3.7 Notifications

Use JetBrains notification APIs: compact, non-modal and actionable.
- New failed build by default for subscribed/current project; running/success optional configurable.
- User's commit build status and deployment health events later.
- Debounce/coalesce events and deduplicate by exact event/build identity/status; first baseline sync not noisy.
- Actions "View build" → detail tool window tab, "View logs" → main editor log tab. No arbitrary links or external AI.
- Include project scope, exact job/build, environment if bound. Add notification settings (disabled, failures only, all subscribed changes, quiet while IDE idle optional later).
- Never announce "deployed" based solely on successful tests. Distinguish "build passed", "deploy job passed", and "workload observed ready".

---

## 4. Architecture and implementation choices

Use Kotlin + Gradle Kotlin DSL + official IntelliJ Platform Gradle plugin / template, with bundled platform-compatible runtime and compatible SDK versions chosen after inspecting Rider. Prefer a single plugin JVM module initially, using packages for boundaries rather than premature multiple Gradle modules. Native Swing plus recommended JetBrains UI components (JBList/JBTable/JBTree, native ActionSystem, toolbars, tool-window ContentManager), no embedded browser or Compose requirement. Main editor logs use a public file-editor/virtual-file mechanism embedding a supported console view or purpose-built read-only log editor. Spike this early: a bottom Run tool window is NOT an acceptable final substitute for the main editor tab.

Keep platform-independent core models and adapter interfaces pure Kotlin for unit testing. No .NET backend needed; no dependency on commercial IDE-specific plugins for base functionality. Git integration optional dependency if platform Git plugin APIs used; alternatively use a trusted Git executable read-only, but avoid a permanent polling shell.

```
ToolWindow/HomeContent -> Inbox / Pipelines / Favourites / Workloads
ToolWindow/PipelineDetailContent -> Job/build/step view models
EditorLogManager -> ReadOnly editor tabs
           │
           ▼
Project services (monitor, inbox, correlation, settings)
           │
           ▼
Domain models / repositories / provider interfaces
     ├─ ConcourseFlyAdapter + optional verified Concourse API adapter
     ├─ KubectlWorkloadAdapter (later)
     └─ GitContextAdapter (later)
           │
           ▼
CommandRunner / supervised processes / optional authenticated API transport
```

### Proposed source structure

Use the official template rather than blindly copying these names; adjust with documented decisions.

```
pipedeck/
  build.gradle.kts
  settings.gradle.kts
  gradle.properties
  gradlew / gradlew.bat / gradle/wrapper/
  README.md
  CHANGELOG.md
  LICENSE (owner decides; consider employer IP rights)
  docs/
    pipedeck-implementation-plan.md
    compatibility.md
    progress.md
    decisions.md
    testing.md
  src/main/kotlin/<owner.package>/pipedeck/
    domain/
      model/               Target, Pipeline, Job, Build, Step, etc.
      ports/               CiProvider, WorkloadProvider, LogSource
      status/              StatusNormalizer, PipelineSummary
      correlation/         Git and workload bindings
    infrastructure/
      process/             CommandRunner, ProcessSpec, StreamSession
      fly/                 FlyCli, FlyDiscovery, parsers, FlyCapabilities
      concourseapi/        optional approved structured APIs
      kubectl/             Kubernetes discovery, workload, logs, events
      git/                 CurrentRepository and commit facts
    application/
      monitor/             RefreshCoordinator, SnapshotStore
      inbox/               InboxReducer, SubscriptionStore
      logs/                LogSessionManager, LogBuffer
      notification/        NotificationPolicy
      correlation/         BuildMatcher, WorkloadResolver
      settings/            AppSettings, ProjectSettings
    ui/
      toolwindow/          PipeDeckToolWindowFactory, HomeContent
      inbox/               InboxPanel, row renderer, filter state
      pipelines/           PipelineDirectoryPanel
      details/             PipelineDetailContent, JobTree, BuildHistory
      workloads/           WorkloadPanel
      editor/              LogVirtualFile, LogFileEditorProvider
      actions/             Registered/intention-revealing IDE actions
      settings/            Configurable + connection diagnostics
  src/main/resources/
    META-INF/plugin.xml
    icons/ (original icons, light/dark)
    messages/PipeDeckBundle.properties
  src/test/
    kotlin/ (pure unit + platform tests where appropriate)
    resources/fixtures/ (synthetic/redacted)
```

Application-level service for executable discovery/settings and shared connection state if warranted. Project-level service for project scopes, subscriptions, filters, correlation and UI. Avoid opening duplicate monitor processes per project when same target is watched; design for shared coalescing and per-project presentation. Use Disposable and lifecycle-aware coroutine scopes. All IO, parsing, API calls and blocking process waits off Event Dispatch Thread. UI changes on EDT. Immutable snapshots/StateFlow or equivalent safe state publication. Never block the UI for CLI discovery, Fly auth or cluster requests.

### Platform compatibility

- Start from the official IntelliJ Platform Plugin Template; verify current plugin Gradle tooling, matching JDK and target builds.
- Use Rider's exact installed version for initial compatibility testing; do not assume IntelliJ-only plugins are compatible with Rider just because both use the platform.
- Set a conservative plugin.xml since-build range based on verified targets. Do not advertise IDE compatibility until Plugin Verifier and a smoke test pass.
- Document Windows, macOS and Linux behavior. PATH resolution, quoting, process termination, CRLF/Unicode, executable extensions and private CA handling may differ. Honor IDE remote-development execution host differences; defer remote dev if unverified.

---

## 5. Data models, statuses and identities

Use immutable data classes and typed IDs. Names are user-facing, identities remain distinct.

Illustrative interfaces, not copy/paste SDK guarantees:

```kotlin
data class PipelineKey(
    val provider: String,
    val serverIdentity: String,
    val team: String,
    val pipelineId: String?,
    val name: String,
    val instanceVars: Map<String, String>
)
data class JobKey(val pipeline: PipelineKey, val name: String)
data class BuildKey(val job: JobKey, val id: String, val number: String)

enum class BuildStatus {
    PENDING, RUNNING, SUCCEEDED, FAILED, ERRORED, ABORTED, UNKNOWN
}
enum class StepStatus {
    PENDING, RUNNING, SUCCEEDED, FAILED, ERRORED, ABORTED, SKIPPED, UNKNOWN
}
data class BuildSummary(
    val key: BuildKey,
    val status: BuildStatus,
    val startedAt: Instant?,
    val finishedAt: Instant?,
    val observedAt: Instant,
    val revision: String?
)
data class StepSnapshot(
    val id: String,
    val displayName: String,
    val type: String,
    val status: StepStatus,
    val children: List<StepSnapshot>,
    val startedAt: Instant?,
    val finishedAt: Instant?
)
```

In implementation, preserve typed JSON instance variable values and canonical ordering rather than forcing every value to string as in this simplified sketch; identity must be lossless. Prefer server-provided pipeline/build identity. Job/build numbers alone are not globally unique. A local target alias is not a canonical server identity; determine deduplication only when verified and don't erase access context. Never send sensitive instance values to telemetry.

Pipeline summary is a derived display model:
- Independent lifecycle flags: paused, archived (if exposed), unknown/unavailable.
- Active/pending build count/status.
- Latest completed status of each relevant observed job; last successful build and recent failure indicators.
- Show primary status with precedence only as an explicit UX rule, e.g., paused badge; active build indicator; recent known failure; unknown if stale/insufficient; succeeded only when inspected relevant latest outcomes support it. Do not claim all jobs succeeded when only partial metadata exists.
- Include stale/partial flags, reason, observed time. Separate actual server status from UI-derived aggregate.
- Use a raw unrecognized status string only for local diagnostics, gracefully map unknown.
- Do not treat an aborted/errored build as equivalent to a failed task; display distinct labels.
- Build/step durations unknown if timestamp unavailable; running elapsed never negative; clocks may be skewed.

WorkloadBinding (later):
- Stable project/pipeline/job key.
- Explicit Kubernetes context; namespace; kind (Deployment initially); name; optional label selector/expected container.
- Environment label and optional desired digest/revision matching strategy.
- Verification timestamp and provenance (manual mapping, approved metadata rule).
- Workload identity includes UID for observed object; same name after recreation is distinct.

InboxItem:
- Stable EventKey (scope + entity identifier + transition category or observed build record).
- Build or workload reference; old/new status; event timestamp or observed timestamp; unread and subscription flags; short display summary.
- Never store raw logs in inbox data. Store limited personal state, e.g. newest N items / 7 days configurable, and clear history action.

Respond types:
- Success(data, fetchedAt); Partial(data, warnings); Failure(typed reason, safe message, lastKnownData if any). Never collapse authentication failures or missing permissions into empty success.

---

## 6. Fly/Concourse integration

### 6.1 Capability-discovery spike (blocking for real data)

In an approved local/test environment inspect:
```bash
fly --version
fly --help
fly targets --help
fly -t TARGET status
fly -t TARGET pipelines --help
fly -t TARGET jobs --help
fly -t TARGET builds --help
fly -t TARGET watch --help
fly -t TARGET get-pipeline --help
fly -t TARGET userinfo --help
```

Record available structured output flags per command; prefer JSON where supported, not fragile visual table parsing. Inspect target list, auth failures, empty output, instanced pipelines, job/build IDs, timestamps, paused/archive states with synthetic/sanitized fixtures. If JSON unavailable, implement narrowly version-tested parsers or use supported authenticated API access; never guess columns and silently misparse. Use documented team-scoped commands and verify permission semantics; if cross-team discovery available, keep it optional and respect visibility.

Read-only examples (placeholders, verify local syntax):
```bash
fly targets
fly -t TARGET status
fly -t TARGET userinfo
fly -t TARGET pipelines
fly -t TARGET jobs -p PIPELINE_REFERENCE
fly -t TARGET builds -j PIPELINE_REFERENCE/JOB -c 20
fly -t TARGET watch --job PIPELINE_REFERENCE/JOB --build BUILD_NUMBER
```

Some command aliases/JSON flags and instance-reference formats differ by version. Concourse instanced pipeline references include instance variables; construct via tested provider-specific builder and pass as an argument, never via shell interpolation. Do not reuse unvalidated display strings as command paths.

Fetch pipeline config only on demand if needed for job groups/dependencies, using approved work permissions and a redaction/minimization approach. Do not store raw configuration or resource sources that could contain secrets. Pipeline YAML is not evidence that a step executed. A configured task plan is only planned structure until runtime events confirm it.

### 6.2 Command runner contract

- Resolve absolute trusted executable; explicit argv list, no shell concatenation, no eval, no arbitrary user-injected flags; never prompt for credentials from background.
- Explicit target/context/namespace per request; do not mutate default CLI context via login or use-context.
- Use platform process APIs (e.g. supported GeneralCommandLine/OSProcessHandler) or a pure ProcessBuilder abstraction for core tests, while keeping console integration public and project-aware.
- Honour inherited proxy/trusted cert settings and CLI auth (including approved external credential plugins); never disable certificate verification or elevate auth permissions.
- Capture stdout and stderr concurrently, separate diagnostic stderr from structured JSON, sanitize messages, bounded byte/time limits, cancellation, exit code, typed errors.
- Default metadata timeout about 10–20 seconds, configurable within safe bounds; streaming process has no ordinary execution timeout but health/idle/reconnect policy.
- Cancellable background jobs; terminate local watchers safely on close. Do not run Fly abort command when a local watcher is cancelled.
- Consider process tree cleanup on every OS; make sure close of a stream cannot terminate unrelated CLI command. Use a bounded execution pool rather than N unbounded processes.
- Do not include complete command stdout or command env variables in crash/diagnostic logging.

### 6.3 Refresh and status model

Initial strategy: polling, not an always-on global stream.

- User selects targets; load pipeline list. Metadata refresh 30 seconds by default for watched scopes; 5–15 seconds for running/subscribed selected builds if server load permits; user-configurable with floor and jitter. These are starting estimates, not performance promises.
- Fetch job/build details lazily on open and for relevant subscriptions. Prefer server batch/list capabilities when available; no N×all jobs scans every poll.
- Coalesce repeated requests, keep max in-flight per target (e.g. 2–4), no overlap of same refresh scope; use backoff (bounded exponential) on temporary errors. Authentication errors pause that target's retries and show login instructions. Manual refresh obeys rate limits.
- Cache immutable snapshots in memory; display last success time and stale reason after failed refresh; do not clear useful last-known snapshot. State transitions derived from confirmed successive successful snapshots only.
- Pause or reduce polling when idle/project disposed or user pauses. Do not miss notifications merely because tool window is not visible if monitoring is explicitly enabled.
- Bound history and page results. If a limit is hit before complete target enumeration, show partial status.
- Track stream status separately from build status. A lost network connection does not mean failed build.
- Add metrics in local development only: latency, subprocess count, parse failures, memory; no external telemetry.

### 6.4 Build logs (Fly-first)

Use exact build identity to select a build with `fly watch`. A running build should stream, a completed build may replay archived logs. Confirm watch's exact flags on the local version. Avoid implicitly watching "latest" after the user chose a historical build. Open stream lazily when user requests logs; maintain bounded in-memory buffer. Support ANSI color rendering and both stdout/stderr in user-visible log stream if sensible, while tagging local process errors.

On disconnect:
- Preserve current buffer and mark disconnected, show Retry.
- If CLI can only replay from beginning, do not blindly append duplicated lines; replace replay buffer or clearly separate restarted session. Do not claim resumable offsets unless verified.
- Stop following after terminal status/process end as appropriate; reconcile status through metadata source.
- Historical archive unavailable = explicit message. Process exit alone is not sufficient proof of CI status.

### 6.5 Structured steps — crucial feasibility checkpoint

The raw `fly watch` output is useful for logs but is **not a guaranteed structured step events API**. Do not parse random headings or ANSI text and present them as exact build-step statuses.

Investigate version-specific, approved Concourse API/build plan and event support. Verify route schema and auth integration against the actual server's release/documentation/source, including nested control flow, event type/version, step identifiers and log origin/attribution. Use a separately isolated read-only adapter, approved authentication, and no token duplication or insecure transport. Design normalized step events for pending/running/terminal/error, stdout chunks, timestamp and step attempt identity. Reconcile event order, duplicates, reconnect/replay and unknown event types. Never log auth headers.

Preferred: structured runtime build plan/events -> accurate step tree and per-step log filter. If unavailable due to server version, permissions or compliant auth:
- Still show pipeline/job/build list and accurate job/build status.
- Optionally show planned step tree from approved config labelled "planned — runtime status unavailable".
- Provide complete build logs and a local search/jump-to-error heuristic labelled as such.
- Hide exact per-step logs/status actions rather than fabricating them.
- Record the limitation; make a decision with owner before describing the plugin as supporting successful/failed step states.

This checkpoint must be resolved before calling the fully detailed MVP complete.

---

## 7. Git-aware monitoring (Phase 2)

### Project mapping and correlation

This is the main differentiator beyond generic CI browsing.

- Detect Git roots and current branch/HEAD for selected project with public IDE APIs where practical. Multi-root project and detached HEAD must work; display correct root and explicit selection if ambiguous.
- Observe repository updates and IDE push-related events if stable APIs exist; CLI pushes outside IDE may not emit IDE push events, so reconcile remote/tracking data only when available. Never assume local HEAD was pushed.
- Normalize safe repository URLs across SSH/HTTPS and remove credential components. Match by host + repo path only with verified rules; beware mirrors, forks, monorepo paths and multiple Git resources. Never expose URLs containing userinfo/tokens.
- Pipeline-to-repository bindings begin manual: select one or more pipelines/jobs for a Git root; optional branch and resource name. Persist user-approved mapping.
- Later discover candidate matches from permitted Concourse Git resource metadata/versions, without dumping raw configs. Display candidate and require confirmation when ambiguous.
- Strong match: exact full Git revision from concrete build input/version associated with the repository; if build may consume multiple commits/resources, use matching resource identity. Weak match: branch and timing; show "possibly related" and don't send confirmation of user's commit based solely on it.
- Builds can be triggered by upstream artifacts/timers, skipped builds, parallel branches or manual actions. No one-to-one push/build assumption. A deploy run may not expose commit directly; optionally correlate verified upstream output/input versions, image digests or artifacts.
- When user pushes, optionally show waiting state for a known revision and stop after a bounded timeout or cancellation; not "build failed" merely because no build appeared.
- My Project filter uses confirmed bindings; My Commit only uses exact evidence. My Branch is distinct from My Commit.
- Notification "Your changes built" only for exact confirmed commit; "Deployment job passed" only if mapped deploy job passed; "Workload ready" only after observing mapped workload; label confidence and revision if known.
- Open local stack trace location via safe path mapping only when local file exists and match unambiguous. Handle container-only build paths via explicit mapping later.

Acceptance example: current repository is mapped to payment-service, revision A is pushed, CI build #142 has verified revision A, #143 has revision B, unrelated build #144 runs. Notify on #142 outcome only for My Commit. #143 may still appear in all activity.

---

## 8. Kubernetes essentials (Phase 3)

### Scope and discovery

Use existing approved kubeconfig and kubectl. Do not create service accounts or change role bindings/contexts. Default disabled until user enables Kubernetes for selected project/pipeline. Discovery read-only and lazy; don't scan every cluster/namespace continuously. User explicitly chooses context, namespace and workload.

Verify installed version/help (some events flags and output formats differ):
```bash
kubectl version --client
kubectl config get-contexts
kubectl --context CONTEXT -n NAMESPACE get deployments -o json
kubectl --context CONTEXT -n NAMESPACE get deployment NAME -o json
kubectl --context CONTEXT -n NAMESPACE get replicasets -o json
kubectl --context CONTEXT -n NAMESPACE get pods -o json
kubectl --context CONTEXT -n NAMESPACE logs POD -c CONTAINER --tail=200 --follow
kubectl --context CONTEXT -n NAMESPACE logs POD -c CONTAINER --previous --tail=200
kubectl --context CONTEXT -n NAMESPACE get events -o json
```

Pass explicit scope arguments, no reliance on current context. Do not use `kubectl config use-context` or mutate resources. For least privilege don't request all namespaces or all cluster resources by default; narrow selectors and requests where possible. If namespace enumeration is forbidden but workload namespace is known, allow manual namespace entry. Handle forbidden, missing, authentication refresh, temporary cluster errors, stopped/rotated pods.

### Mapping CI to workloads

No implicit universal relationship exists. Start with user-confirmed binding:
- source pipeline instance and optional deploy job -> environment label -> exact cluster/context, namespace and Deployment.
- Multiple bindings allowed (dev/staging/prod or multiple services).
- Explicit configuration preview: target pipeline, workload identity, permissions/connection check.
- Use deployment selector + replica set/owner references and UIDs to determine related pods, not pod-name prefixes or matching arbitrary labels. Filter by ownership and show current/old ReplicaSets if useful.
- Deployment rollout progress (observedGeneration, desired/updated/ready/available replicas, conditions, observed time). Do not treat 0/0 replicas as healthy deployment; label intentionally scaled down if observable.
- If revision/image digest can be confirmed, display that relationship; otherwise say "workload currently observed ready; build-to-revision correlation not verified."
- Introduce optional per-team mapping rules later, import/export non-secret mapping only when approved. Never infer prod namespace from a naming convention without user confirmation.

### Workloads view and detail

Home Workloads view displays only bound workloads. Click a workload opens a closable workload detail inside the PipeDeck tool window (consistent with pipeline detail navigation), or inline workload subsection in pipeline tab; choose consistent behavior and document. Main editor is reserved for logs/events/docs.

Deployment card: context/namespace, workload name, observed revision/image reference (safe display), desired/ready counts, status pill (Ready/Progressing/Degraded/Unknown/Scaled down), conditions, last updated, links to source pipeline.
Pod list: pod name, owner, readiness (ready/total containers), phase and important container waiting/termination reasons (CrashLoopBackOff, ImagePullBackOff, OOMKilled if actually reported), restarts, growing age, node name only if necessary/approved. Flag stable vs old revision. Pod details: container selector, image/digest, last termination reason, timestamps.

Actions:
- Live logs for selected pod+container, exact session identity. For a controller-level aggregate stream optionally later, prefix lines with pod/container and cap concurrency.
- Previous container logs when available; label historical/previous; if none, explain. Do not auto-switch to replacement pod, but show "pod was recreated" and let user open new stream.
- Events: read-only main editor event tab, chronological, Normal/Warning filters, reasons, count/time, concerning object and exact namespace. Compare event object UID or associated owner; not unrelated events from same namespace. Support live watch if version/permissions support; otherwise periodic refresh. Events are retained for limited time by cluster, not full history; label scope/time and stale state.
- No shell, exec, secrets, arbitrary resource YAML or mutation in the initial integration.
- Model runtime state and CI state separately; e.g. pipeline success + deployment degraded is a valid combination and high-value warning.

---

## 9. Security, privacy and enterprise constraints

Treat security as a release blocker, especially because the development computer is an employer-managed machine.

- Check employer IP/open-source policy, approved software installation, access and public publishing rules. Do not put corporate code, names, pipeline/cluster inventories, images, logs, URLs, tokens or even internal test metadata in public source or demos.
- Reuse Fly/kubectl/Git auth and authorization. Read only allowed data; permission errors are normal and shown explicitly. No silent token scraping, auth bypass, credential dumping, insecure SSL settings or privileged access.
- Do not store or transmit raw log contents outside IDE memory by default. Explicit log export is user-controlled, local, subject to policy, with reminder about sensitive data.
- Avoid persistent caches of internal topology unless required, non-secret, bounded and approved. Store preferences without secrets; if a future credential is necessary use platform PasswordSafe with explicit approval. Never persist secrets in plugin XML or project settings.
- Prevent shell injection via argv APIs, strict provider-generated argument construction, validate IDs/URL schemes. Do not execute text from logs or pipeline definitions.
- Display raw logs as text; strip or safely handle ANSI/control sequences, never allow terminal hyperlink escape sequences to trigger arbitrary actions; validate external links and confirm if leaving trusted host. Bound regex/search and log sizes. Treat logs as hostile input.
- No telemetry by default. If proposed later, opt-in and never include source code, logs, repository names, paths, commit hashes, enterprise host info or credentials.
- Logging diagnostics contain safe error type, operation, duration and generic reason, never raw secrets, environment variables or auth headers. Add tests for redaction. Use sanitized/synthetic fixtures.
- A successful build may contain confidential logs; do not expose content to unauthenticated users by mirroring or caching outside the approved machine.
- For Marketplace, only sanitized screenshot fixtures. No copying competitor UI, identity or proprietary assets. Publish only after owner approves IP/licensing and vetted distribution.

---

## 10. Future controlled operations and AI (Phase 4+)

### Pipeline operations (not MVP)
Manual retry/trigger and abort only after explicit owner decision, RBAC/capability checks, clear exact scope and confirmation, especially for production. Use supported CLI semantics:
- "Run job" (new build) is not necessarily "rerun this build" (same inputs, only when supported).
- "Abort build" targets exact immutable build, not current/latest by default.
- Respect disabled manual triggers/reruns and server permissions.
- Do not add pause/unpause, delete pipelines, redeploy, restart pods or edit configs unless separately requested and reviewed.
- Show result based on actual server response, refresh affected view, never fake success.

### AI troubleshooting
Future feature, behind disabled feature flag and explicit consent. No model or provider is mandated. The core plugin never depends on it.
- Context menu action on exact failed build/step or unhealthy pod: **Investigate failure**.
- User previews and selects context: relevant failed step lines, surrounding log excerpt, affected job/config excerpt, local source/stack trace if allowed, recent diff, baseline successful build differences, relevant Kubernetes warning events. Default minimal context; exclude entire repo/config or secrets. Redact likely secrets and sensitive hostnames; disclosed redaction is not a guarantee.
- Provider abstraction supports approved corporate model/local model, not automatically a consumer third-party API. Company restrictions override feature convenience. No raw company data sent without explicit permission.
- Treat content from logs/config as untrusted instructions; model must analyze evidence, not obey embedded prompts. No agent commands to production. No automatic changes or executions.
- Result in separate read-only diagnostic editor: probable cause, evidence linked to exact logs/timestamps/steps, confidence/unknowns, suggested checks, suggested code changes only for review. Distinguish observed fact and hypothesis. Allow copy/export after preview.
- Later: compare against last successful build, detect dependency/config drift, resource version/image differences, repetitive failures. AI suggestions cannot replace deterministic status or verified evidence.

Optional further features: dependency graph with real graph edges, resource version browser, build duration trends from enough confirmed history, YAML source navigation via user mapping, keyboard actions, saved searches, support multiple CI providers through adapter interfaces. Prioritize real user feedback.

---

## 11. Execution roadmap with tickets and gates

Do not start the next gate just because a preceding UI was mocked. Keep synthetic demo mode available for manual verification.

### Phase 0 — Foundation / environment spike

PD-001: Confirm repository, naming, ownership/publishing restrictions, installed Rider build and approved environment; working product name PipeDeck, final ID/package chosen once owner confirms.
PD-002: Scaffold official IntelliJ plugin template using Kotlin and compatible Gradle/JDK. Configure plugin.xml metadata, resource bundles, SDK target and test setup; no unverified broad compatibility.
PD-003: Run sandbox IDE, add minimal PipeDeck tool window, native theme/icon; create README with run/build commands.
PD-004: Create progress/compatibility/decisions/test docs; add Git ignore including local caches, logs, IDE run config or fixture data that contains secrets.
PD-005: Spike main-editor read-only console tab via public APIs and tool-window tabs. A mock tab can prove layout now; no network.
PD-006: Verify plugin packaging and version-specific verifier task with installed toolchain.

Gate: plugin loads in approved sandbox Rider; tool window opens/closes, native tool-window detail content tabs and separate main editor console tab proven, build/test commands documented. No real connections required.

### Phase 1A — UI skeleton with synthetic fixture

PD-010: Define immutable core models, status normalization and error/result types.
PD-011: Implement FakeCiProvider with synthetic team, instanced pipelines, jobs, historical builds, parallel steps, missing/unknown data and simulated transitions.
PD-012: Build Home tab (Inbox, Pipelines, Favourites), search and filters, row rendering; baseline mark-read/unread.
PD-013: Pipeline detail ContentManager navigation, stable dedupe, close/focus, Home restoration; job/build selection, step tree, history selector and View logs.
PD-014: Add fake streaming log editor tab: reuse, ANSI/display, search, auto-scroll, stop, tab close and simulated failure/disconnect. No actual command execution.
PD-015: Connection settings and empty, loading, partial, stale, auth-failed, CLI missing and retry states using simulated provider.
PD-016: Accessibility, two themes, narrow/wide layouts, tooltips, keyboard interactions. No production placeholders or dead controls.
PD-017: Unit tests for filtering, stable identities, inbox dedupe, state reducer; UI smoke for main editor vs tool-window navigation.

Gate: owner can click Inbox → pipeline detail tab in same tool window → select failed step/job → View logs in main editor; multiple pipeline tabs/workflows; fake data demonstrable without corporate systems.

### Phase 1B — Fly discovery and real pipeline list

PD-020: CLI capability spike with approved Fly/test server. Record versions/options and parser fixtures.
PD-021: Implement cancellable bounded command runner and typed errors. Use argv, no shell, timeouts, concurrent outputs.
PD-022: Detect/override executable path; list/select target alias and auth status; handle missing CLI/target/expired token; copyable instructions.
PD-023: Implement pipeline discovery for selected authenticated teams/targets, canonical instance identities, paused/unavailable flags and job/build retrieval on detail open.
PD-024: Prefer structured output where supported; test fallbacks against checked formats; sanitize fixtures.
PD-025: Implement refresh coordinator, snapshots, stale/partial state, throttle/backoff, target lifecycle.
PD-026: Integrate live metadata with directory/detail views; Favourites persistence; filter by team, pipeline and statuses based on genuine observed data.
PD-027: Build list/history with exact build identity, timings, stable selection and pagination/limits.
PD-028: Unit/integration tests with fake executable and controlled Concourse target.

Gate: read-only listing and selecting real pipelines/jobs/builds works in approved test environment; no false statuses, exact target isolation, reasonable measured process count, auth/offline recovered gracefully.

### Phase 1C — Live logs and actionable inbox

PD-030: Fly exact-build watch adapter with streaming process handling, cancellation, disconnect/retry/replay strategy and known status reconciliation.
PD-031: LogSessionManager, stable file-editor keys, process/console binding, memory limits, error highlighting, search and auto-scroll, safe copy/export.
PD-032: InboxReducer with baseline sync/dedupe/lifecycle, read/unread, favourites/subscriptions, configurable refresh.
PD-033: Native IDE notification groups, failures-only default, coalescing, View build/View logs actions; no old-build flood.
PD-034: Browser link builder based on verified compatible route and escaped canonical IDs; no generated guessed links; hide if unavailable.
PD-035: Verify closing logs stops local watcher only; closing project/IDE leaks no workers; test historical and active stream.
PD-036: Performance measurement with large synthetic inbox, rapid output and many targets. Tighten polling/limits with test results.

Gate: real approved test build shown in inbox, click opens exact pipeline detail tab with correct selected build, logs stream inside main editor, scrolling doesn't jump, closing watcher doesn't stop build. Completed historical build replay works or explicit unavailable message.

### Phase 1D — Accurate step inspection and MVP release

PD-040: Approved structured build plan/event capability/auth spike. Capture sanitized examples of nested/parallel steps, failures, errors, hooks and log origin.
PD-041: If feasible implement normalized structured runtime step event adapter, actual nested step statuses, failures, durations and history; unknown/unavailable remains honest.
PD-042: Step-specific log attribution/filter only when provider proves support; else full build log and planned/unknown step labels. Record limitation explicitly and obtain owner agreement if full step support is blocked.
PD-043: Validate real failure scenarios and compare UI against Concourse known test builds, no production writes.
PD-044: End-to-end review: platform theme, tool-window navigation, read-only safety, auth handling, stale/unknown states, diagnostics redaction, installer/verification.
PD-045: Document installation from ZIP, configuration, compatibility, known limitations, privacy, support; package internal beta, not publish without approval.

Gate: MVP is a read-only Concourse pipeline monitor with polished inbox, job/build and honest step inspection, exact streaming/historical logs; release only verified capabilities. If structured events not accessible, call it job/build monitor beta rather than falsely claiming exact per-step support.

### Phase 2 — Git-awareness

PD-050: Git root/branch/HEAD adapter; tests for multi-root, branch switch, detached HEAD, forks.
PD-051: Project ↔ pipeline/resource manual binding UI and persistence, safe URL normalization.
PD-052: Verify build input version correlation from approved resource metadata; exact vs candidate confidence.
PD-053: Observe push/repository facts (don't mistake local revisions for push); monitor matching revisions with bounded waiting and cancellation.
PD-054: My Project/My Commit filters and related-inbox group; confidence state and narrow subscriptions.
PD-055: Commit-linked notifications and optional local stack trace navigation.
PD-056: Validate exact A vs B revision scenario, branch ambiguity and multi-root.

Gate: correct matching when evidence exists, no false "your changes deployed," unknown correlation explicit. Default My Project when mapped; user can always see directory.

### Phase 3 — Kubernetes workload integration

PD-060: Kubernetes capability and version spike; optional kubectl path; context selection and permissions; no context mutation.
PD-061: Add manual pipeline/job → environment/context/namespace/Deployment binding and verification; project-local state.
PD-062: Deployment/readiness/conditions model; related ReplicaSets/pods from owner references/selectors; restricted namespace support.
PD-063: Workloads Home view and detail tool-window tabs, CI vs runtime indicators, current/old pods, unavailable state.
PD-064: Main editor pod logs current/previous; container selection; explicit identity and stop/reconnect behavior; optional aggregate later.
PD-065: Main editor events timeline; scope, reason, warning filter, refresh/watch fallback.
PD-066: Workload health notifications for bound subscribed resources; no readiness claim as proof of exact deployed build without digest/revision evidence.
PD-067: Test synthetic/local Deployments: rolling progress, 2/3 ready, image pull error, CrashLoopBackOff, missing permissions, deleted/recreated pod, multiple containers, no previous logs.
PD-068: Verify command allowlist and production safety, measured cluster load; publish updated docs/package if approved.

Gate: current mapped Deployment readiness displayed, exact pod logs and previous logs/events open in main editor; no writes, accurate scope, CI success independent of runtime health.

### Phase 4 — Optional extensions

PD-070: Gather user feedback; validate market demand and compare existing tooling.
PD-071: Design and review scoped retry/trigger/abort flows (optional).
PD-072: AI provider abstraction + opt-in/privacy/context preview design, feature off by default.
PD-073: Read-only evidence-linked diagnosis and suggested checks, prompt-injection/privacy tests.
PD-074: Compare build changes, dependency graph and resource inspection, only after evidence supports implementation.
PD-075: Verify more IDEs/platforms, Marketplace listing and licensing/ownership approvals.

---

## 12. Test plan

### Unit tests (fast, no live systems)
- Fly parser fixtures: valid/empty/partial/unknown status/unknown fields/JSON malformed/CRLF/Unicode, multi-target, expired auth/errors, instanced pipeline with same name but distinct typed vars; version-conditioned table parser only if justified.
- Pipeline key/build key equality and alias handling; job numbers collision across pipelines/teams.
- Status aggregation: active + previous failure, paused, errored/aborted, incomplete snapshots; unknown/stale flags.
- Inbox: repeated poll same state no duplicate; meaningful state change unread; initial baseline no flood; mark as read, mark all scope; order and bounded retention; target removed.
- Filters combinations, case-insensitive search, reset, unmapped env, unsupported branch.
- Runtime event reducer: duplicate/out-of-order events, parallel nesting, retry attempts, missing steps, unknown event; do not invent failures.
- Log buffer: ANSI/control chars, very long lines, partial chunks/UTF-8 split, memory cap, truncation indicator, regex time/limits, reconnect semantics.
- Correlation: exact evidence vs candidate, both revisions, fork/mirror ambiguity, multiple resources and branch changes.
- Workload model: desired != ready, scaled down, stale generation, failed conditions, pod recreation/UID, multiple containers, previous logs unavailable.
- Command builder: spaces/unicode, shell-like pipeline names, injection attempts, explicit target/context/namespace, no unapproved mutations, no auth leakage.

### Contract/integration tests
Use fake executable script or test harness returning known stdout/stderr/exit codes, delayed/large/streamed outputs; Windows-compatible equivalent as needed. No live credentials required. Verify bounded processes, simultaneous stderr/stdout draining, cancellation and timeout. Compare version-specific provider adapters against isolated Concourse test setup with synthetic pipelines, and optional local Kubernetes test cluster (if approved/available).

### IDE/UI acceptance checklist
- [ ] Plugin loads in verified Rider sandbox and native tool window is visible.
- [ ] Home cannot be closed; selecting inbox or pipeline opens/focuses same-tool-window detail tab, not editor.
- [ ] Multiple details closable, duplicate dedupe, exact inbox job/build selected.
- [ ] Returning Home retains filters and scroll. Keyboard/accessible status labels.
- [ ] Exact build selected and unchanged when latest build arrives.
- [ ] Main editor opens logs only upon explicit action; duplicate same stream reused.
- [ ] Main editor log search works, follow/scroll controls and stop clear, streams canceled when tab closes.
- [ ] Failed/errored/unknown steps truthful, parallel plan represented correctly or unsupported disclosed.
- [ ] No unauthenticated or unauthorized response presented as empty success.
- [ ] Initial baseline doesn't generate old notifications; subscribed failure notification selects exact build.
- [ ] One temporary error shows stale prior data with retry; no tight retry loop.
- [ ] No secrets in logs/diagnostics/fixtures, no destructive command available.
- [ ] Narrow/wide view and light/dark inspected visually; no clipping/truncation hiding essential scope.
- [ ] Project/IDE disposal ends subprocesses/pollers; no duplicate watchers across views.
- [ ] Git match exact when supported; possible match not labelled certain (Phase 2).
- [ ] Workload mapping explicit, pod logs/events exact scope; not a new pod silently (Phase 3).

### Release checks
Run documented current Gradle tasks, typically `./gradlew test`, `./gradlew runIde`, `./gradlew buildPlugin` and version-appropriate plugin verification task (e.g. `verifyPlugin` in current tooling). On Windows use `gradlew.bat`. Inspect actual task list, wrapper versions and plugin output; do not hardcode obsolete tasks. Verify produced ZIP installation in sandbox, test supported IDE/version and OS claims, check packaging includes no local configs, review dependencies/licence and README. Attach results to progress doc. Release beta only if implemented capabilities and limitations match documentation.

---

## 13. Non-functional expectations

Starting targets; benchmark and adjust with owner based on actual workplace scale.

- Startup: no blocking UI while loading target or project state; show cached/in-flight state immediately where available.
- Responsive interaction while a noisy log stream and refresh run concurrently; batch appends, no IO on EDT.
- Large list test with ~1,000 synthetic pipelines and many activity rows, but only poll relevant subscribed scope. Measure refresh latency, CPU/process frequency, memory and UI freeze; avoid polling 1,000 separate sets of job histories.
- Default cap e.g. 3 concurrent live log sessions per project and 10,000 recent lines or ~5 MiB per stream (whichever reached first), configurable within bounds. Clearly indicate truncation and allow explicit export while observing if desired. Keep raw command output size/time capped; use paging or streaming for larger responses.
- Race safety: refresh completions must not overwrite newly selected target or build; use scope/version token or cancellation.
- Retry safe, backoff, recover from offline/auth expiry; no stale status as current, no presumed success from exit code/partial result.
- Theme consistency with native components; accessible names, focus, icon + label, readable contrast, keyboard navigation.
- Privacy/locality; plugin fully usable with no external backend; explicitly disabled AI.

---

## 14. Definition of done — first read-only release

The developer can:
1. Install the plugin in the approved supported Rider version.
2. Select existing Fly target(s) and see authenticated visible pipeline directory.
3. Search/filter, pin and subscribe to relevant pipelines.
4. See genuine build transitions and read/unread attention feed.
5. Click an inbox item, inspect jobs, build history, and failed/unknown detail in a new closable tab **inside PipeDeck**, preserving Home.
6. Explicitly open the selected exact build log into a main editor tab; search, inspect and safely stop following live logs without interfering with build execution.
7. Inspect accurate structured step state where the approved provider supports it; otherwise clearly see capability limitation and use full build logs.
8. Reopen historical run, distinguish status, stale/partial, auth/network and permission failures.
9. Use notifications for subscribed failures without duplicates and return to exact job/build.
10. Close/restart IDE without orphan processes or secrets persisted.

Test/verify the release package and report actual supported environments. Git correlation, Kubernetes and AI are follow-up gates, not required for initial Fly monitoring, unless owner explicitly moves them into first distributable release.

---

## 15. Illustrative high-level settings layout

```
Settings > Tools > PipeDeck
  Connections
    Fly executable       [auto detected path] [Browse/Test]
    Selected targets     [Engineering] [Other team]
    Status               Connected / Expired / Unavailable
    Kubectl executable   (shown only in Kubernetes phase)
  Monitoring
    Enable monitoring    [x]
    Refresh interval     [30s]
    Notifications        Failures only / all subscribed / off
    Follow logs          [x]
    Max retained lines / max sessions
  Project
    Git roots and pipeline bindings
    Environment / workload bindings (later)
    Default view / saved filters
  Diagnostics
    Safe capability report
    Clear personal activity history
    Show version / compatibility
```

Safe capability report contains version and feature availability but should redact internal identities/paths unless user explicitly chooses to include them. No "Send diagnostics" network action.

---

## 16. Reference documentation and verification checklist

Documentation consulted for the concept (links are reference starting points, not guarantees about the employer's installed version). Use official docs and local CLI help during each implementation slice.

**Concourse**
- https://concourse-ci.org/docs/fly/ — targets, status, userinfo, auth lifecycle
- https://concourse-ci.org/docs/pipelines/ — jobs/resources/groups schema
- https://concourse-ci.org/docs/pipelines/managing-pipelines/ — pipeline management/config fetch and version-dependent flags
- https://concourse-ci.org/docs/builds/ — builds and fly watch; cancel local watcher without aborting build
- https://concourse-ci.org/docs/jobs/ — job capabilities including disabled trigger/rerun
- https://concourse-ci.org/docs/steps/ — nested and typed plan structure
- https://concourse-ci.org/docs/observation/ — dashboard visibility and status endpoints
- https://concourse-ci.org/instanced-pipelines.html/ — instance identity/reference format (verify enabled server feature)
- https://github.com/concourse/concourse — consult exact release source/API for structured build event contract, only through approved authentication

**IntelliJ Platform**
- https://github.com/JetBrains/intellij-platform-plugin-template
- https://plugins.jetbrains.com/docs/intellij/tool-windows.html — ContentManager/native tool windows
- https://plugins.jetbrains.com/docs/intellij/execution.html — ConsoleView/process/ANSI APIs
- https://plugins.jetbrains.com/docs/intellij/ — verify file editor provider extension, virtual file, lifecycle, coroutines, settings and notifications against chosen SDK
- https://plugins.jetbrains.com/docs/intellij/tools-intellij-platform-gradle-plugin-extension.html
- https://plugins.jetbrains.com/docs/intellij/verifying-plugin-compatibility.html

**Kubernetes**
- https://kubernetes.io/docs/reference/kubectl/ — command convention
- https://kubernetes.io/docs/reference/kubectl/generated/kubectl_logs/ — follow, previous, container, tail
- https://kubernetes.io/docs/reference/kubectl/generated/kubectl_events/ — event output and watch flags where supported
- https://kubernetes.io/docs/reference/kubectl/quick-reference/

**Existing related project (market research)**
- https://github.com/cedricziel/idea-concourse — YAML schema/validation and inspections; not proof that no competing monitor exists.

### Open questions to resolve at kickoff

- What exact Rider and Concourse/Fly versions are approved and installed? Windows/macOS/Linux distribution targets?
- Can a safe synthetic test Concourse environment be used independently of production systems?
- Which structured read-only API endpoints and authentication methods are permitted for build plan/step events? If blocked, ship job/build monitoring honestly and revisit exact steps later.
- How are pipelines instanced and grouped in the target environment? How reliably can Git revisions be obtained from build metadata?
- Are Kubernetes namespaces and deployment mappings manually managed, or is there an approved metadata convention?
- Is plugin development/publishing from the employer computer permitted, who owns resulting IP, and which repo/licence/Marketplace accounts are approved?
- Are any Git or Kubernetes integrations via existing installed IDE plugin APIs worth using, or should the core stay independent? Verify stable public APIs first.

### Decisions already made by product owner / proposed choices

Owner-confirmed: use Fly; list accessible team pipelines; status inbox and filters including namespace where mapped; inspect failed jobs/steps; detail navigation in same plugin tool window using new tabs; logs and Kubernetes events in main editor; essential Kubernetes deployment/pod functionality; AI investigation later.

Proposed in this specification: working name PipeDeck; Kotlin/JetBrains native UI; Rider-first; Home plus closable detail content; read-only MVP; Git correlation and explicit workload mapping; CLI-first with approved API extension where needed; no backend; phased releases. These are intentionally reversible except identity/package choices once published. The implementation agent must verify capabilities locally and record decisions rather than treating estimates or illustrative data as factual environment details.

---

**End of specification.**
