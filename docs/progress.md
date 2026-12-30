# Progress

Scope: Phase 0 and Phase 1A done (gate confirmed 2026-12-17). Phase 1B: PD-020 spike done; PD-021 command runner and PD-022 connection settings, PD-023 pipeline discovery and PD-024 build/job state and PD-025 refresh coordinator done; live UI integration (PD-026) next.

| Ticket | Status | Evidence |
|---|---|---|
| PD-001..004 environment, scaffold, build | Done | `build`, `test`, `buildPlugin` succeed; see compatibility.md |
| PD-005 main-editor read-only log tab spike | Done (automated smoke on IDEA; manual on Rider confirmed by owner) | NavigationSmokeTest; runIde loads plugin |
| PD-006 packaging + verifier | Done | zip built; verifier: Compatible on RD-262.10315.191 |
| PD-010 models/status/results | Done | DomainTest |
| PD-011 FakeCiProvider | Done | FakeProviderTest |
| PD-012 Home UI/search/filters/read-unread | Done; logic unit-tested, UI confirmed manually by owner on Rider | InboxFilterTest |
| PD-013 detail tabs, history, step tree, View logs | Done; UI confirmed manually by owner on Rider | smoke renders detail panel (layout checked via PNG) |
| PD-014 fake streaming log tab | Done; buffer unit-tested, UI confirmed manually by owner on Rider | LogTest |
| PD-015 settings + states | Done; confirmed manually by owner on Rider | |
| PD-016 accessibility/themes/layout | Done for 1A: accessible names, text+icon status, narrow layouts; owner checklist passed | |
| PD-017 tests | Done: 46 unit + 3 platform smoke (IDEA only, incl. offscreen detail/list/log render) | testing.md |
| Release 1.0.1 (Marketplace verifier fix) | Done | decision 81; verifier Compatible on 251/252/253/262/263 with no terminal ignore |
| Release 1.1.0 (decisions 82–88) | Released by tag v1.1.0 (release workflow) | 241 tests green (2 live skipped); verifier Compatible on 251/252/253/262/263; `build/distributions/pipedeck-1.1.0.zip` |
| CI + tag-triggered publishing (decision 88) | Done; publishing needs `PUBLISH_TOKEN` secret | `.github/workflows/ci.yml`, `release.yml`; local no-IDE simulation green |

| Log colours and timestamps (decision 89) | Done | LogTest, FlyListingTest; 244 tests; verifier Compatible on 251/252/253/262/263 |
| My branch for PR instances (decision 90) | Done | PrBranchesTest, InboxFilterTest; 247 tests |
| Helm release links (decision 91) | Done | ReleaseTest; 252 tests |
| Release-first linking (decision 92) | Done | ReleaseTest; 255 tests |
| Runtime cards in a grid (decision 93) | Done | CardGridTest; 257 tests |
| Runtime and events polish (decision 94) | Done | manual; 257 tests |
| Runtime as columns, step 1 (decision 95) | Done | ReleaseTest nav tests, columns smoke test, ColumnsLayoutTest; 261 tests; verifyPlugin 5 IDEs |
| Namespace discovery via HNC, background scan, cache, auto-links (decision 87) | Done | NamespaceDiscoveryTest, KubeSafetyAuditTest; live HNC tree checked on sky-cks-cti-dev-eu-west-1-eks |

## Phase 1A gate
**Confirmed 2026-12-17.** The owner ran the manual checklist in testing.md in the sandbox Rider (RD-262.10315.191) and it
passed: Pipelines list → in-tool-window detail tab → failed job/step → View logs → main editor tab, multiple pipeline
tabs, fake data only.

## Deferred / known gaps
UI revision: Inbox/Favourites tabs merged into one Pipelines list with chip filters (see decisions 15-16); unverified visually.
Row redesign (decisions 17-19: job marks, lead text, tags, compact mode, group headers); unverified visually.
Grouping of repeated failures, project/environment filters, ANSI colour, stack-trace links, persisted inbox, live Fly (Phase 1B).
Detail view redesign (decisions 20-22): header toolbar, compact job list, build meta/actions, flat step list with timeline; layout checked offscreen, icons/toolbar unverified in Rider.
Instance groups (decisions 23-26): Group by Pipeline default, instance chips, var facets, auto-expand, recent-builds column; checked offscreen, icons unverified in Rider.
Log tab redesign and empty-log fix (decisions 29-30); settings page registration fixed.
Header declutter (decision 31): view options menu, one-row filters with More, quiet count, DEMO chip, mark-read in ⋮; view-options icon unverified offscreen.
Project/branch focus (decision 32): This project scope, manual linking (menu + dialog), My branch from Git roots; demo web-portal has branch instances.
Row bell replaces the star (decision 33); detail toolbar uses the same outlined/filled bell; favourite and subscription decoupled.
PD-020 Fly capability spike done read-only on owner-approved target (docs/fly-capability.md, synthetic fixtures in src/test/resources/fly/8.3). Phase 1B code not started.
PD-021 command runner: `ProcessCommandRunner` (absolute executable, argv only, stdin closed, concurrent stdout/stderr drain with byte limits, 20s timeout, process-tree kill on timeout/cancel, bounded concurrency, separate un-timed `stream` for `fly watch`), `FlyErrors` (strips the version warning; typed failures with sanitised messages and a copyable login hint), `FlyExecutable` (override, PATH, Homebrew/usr/local/~/bin). 8 tests with fake shell executables; 54 unit tests total.
PD-022 Fly connection: settings (Data source Demo/Fly, fly path with detection, target from `fly targets`, team), read-only Test Connection (`userinfo`), `FlyConnection` preflight (target exists, Fly-reported expiry checked locally before any network call, server accepts the session, user can see the team), typed failures with a copyable `fly -t X login` in the banner, demo-only UI hidden in Fly mode. `FlyCiProvider` reports the connection only (no pipelines yet). 59 unit tests.
PD-023/024 Fly listing: `FlyJson` (pipelines/jobs/builds; typed instance vars; unknown shape → incompatible CLI, bad entries skipped and reported), `FlyRefs` (JSON-quoted instance refs, verified live: unquoted `pr:272` is "resource not found"; canonical server identity), `FlySnapshots` (pure snapshot builder), real `FlyCiProvider` (pipelines + team builds feed, 7-day first load then one page with gap catch-up, `fly jobs` for up to 24 active pipelines per refresh, exact jobs on detail open via new `CiProvider.pipeline`, job history via `builds -j`). Incomplete pipelines with no builds say "No recent activity". 68 unit tests. Live: runway 7-day feed = 1,661 builds in 0.8s.
PD-025 refresh coordinator: `RefreshPolicy` (visible = configured interval; hidden with subscriptions and notifications = at most 60s; hidden otherwise = 5 min; bounded exponential backoff to 5 min; 10% jitter; refresh on show when due), driven by tool-window visibility. `LastKnownCache` keeps the last successful snapshots per data source/target/team in the IDE system directory (metadata only, atomic write, at most once a minute plus on close) and shows them after a restart as "Last known status from HH:MM (previous session). Refreshing…" (stale, no inbox events) until the first refresh succeeds. Existing: no overlapping refreshes, auth/target failures stop retries, manual refresh spacing, stale banner. 72 unit tests. Live: runway 217 pipelines cached.
PD-027 Fly logs: `fly watch -b ID [--team]` through the stream runner (no timeout, at most `maxLiveSessions`, cancel kills the local process only). `FlyLogs` maps the stream: exit code ignored (failed builds exit 201), a stderr diagnostic gives "unavailable" (nothing received, e.g. expired login with the login command) or "disconnected" (partial output). Mode is Historical for builds known to be finished, else Live. 75 unit tests.
PD-026 (part): idle pipelines (no builds in 7 days; 134 of 217 on runway) get their last status from `fly jobs` once in the background, 12 per refresh after active ones, no banner; missing favourites only counted within the shown server/team.
PD-028 fake Fly: `FakeFlyTest` runs the real process runner against a fake `fly` script (healthy listing + logs, expired login, offline, malformed output, oversized output, missing executable) and checks only read-only subcommands ran. 82 unit tests.
Favourites moved to the pipeline level (decision 39): star on group headers, small star on ungrouped rows, subscriptions stay per instance; per-instance favourites migrated. 83 unit tests.
Phase 1B gate prep: fixed complete logs shown as Disconnected (version warning printed with the absolute fly path); status filter "No status / no recent activity"; no team filter (decision 40); process counts measured on runway (testing.md). Awaiting owner sign-off of the Phase 1B gate.
Phase 1C started (owner signed off the Phase 1B gate on runway). PD-034 browser links (decision 41) and PD-033 per-pipeline notification coalescing (decision 42). 85 unit tests. Next: PD-030/035 log reconnect and process-leak checks, then PD-036 performance.
PD-030 log reconnect with replay de-duplication (decision 43) and status re-read when a live log ends; PD-035 verified by real-process tests (closing a log or the project kills only the local `fly watch`). 91 unit tests. Next: PD-036 performance.
PD-036 performance: synthetic 2,000-pipeline / 5,000-build / 30 MB-log suite (`PerformanceTest`, results in testing.md) all well inside budget; no limit changes. 93 unit tests. Next: Phase 1C gate (owner, in Rider).
Status colours aligned with Concourse (decision 44): amber running, grey pending, failed shown as a red filled dot; fixed duplicated 'structured steps' message.
Fixed log tab Disposer leak (panel now parented to its FileEditor; reported at IDE shutdown).
Several teams per target (decision 45), amber clock / grey dashed ring status icons, searchable instance-variable filters, View Options in the filter bar (decision 46). 96 unit tests.
PD-040 spike done (docs/fly-capability.md): plan + events give exact step attribution; needs owner decision on fly curl token-in-argv exposure before PD-041.
Decision 47: fly curl rejected; PD-041/042 deferred; release = job/build monitor beta. Next: PD-043..045.
PD-044/045 done (decision 48): allowlist guard, internal APIs removed, capability report, verifier on Rider 262 + IDEA 263, 0.1.0-beta.1 ZIP, docs/install.md. Remaining owner checks: ZIP install from disk, Phase 1C gate.
Phase 2 started. Decision 49: candidate-only commit correlation. PD-050 done: RepoState/RepoUrls/PushState/RepoChanges + Git4Idea adapter (public API), 5 tests. Next: PD-051 bindings (Git root + Concourse git resource, needs 'resources'/'resource-versions' in allowlist).
PD-051 done (decision 50): Git resource + Git root per linked pipeline, unambiguous suggestions, read-only `resources`/`resource-versions`. 106 unit tests. Next: PD-052/053 candidate correlation (detected-by-Concourse after push).
Automatic discovery of this project's pipelines (decision 51): name shortlist verified by Git resource repository, optional full scan with Cancel, Link/Review/Dismiss banner; monorepo sub-project names shortlisted, "Search for more…". 111 unit tests.
PD-052/053 done (decision 52): push detection (not pull), bounded following of the pushed commit via resource-versions with Cancel, exact detection vs candidate builds, banner. 115 unit tests. Next: PD-054 related group and confidence labels.
UI fixes: filter chips wrap onto extra lines in narrow tool windows; "Link Pipelines…" (+) button in This project view and "Find Pipelines That Build This Project" in the ⋮ menu (re-scan, restores dismissed); count includes collapsed groups.
PD-054 done (decision 53): "Related to your push" group in This project (candidate/exact labels, opens the build), narrow refresh of followed pipelines, no My Commit filter (Fly has no exact evidence). 116 unit tests. Next: PD-055 notifications with confidence.
PD-055 done (decision 54): "Possibly related to your push" notifications (exact wording only with exact evidence, no duplicate generic balloon), source locations in build logs link to unambiguous local files (setting, F4). 119 unit tests. Next: PD-056 validation (A vs B, branch ambiguity, multi-root) and Phase 2 gate.
PD-056 done (decision 55): Phase 2 scenarios validated end to end (A vs B, exact vs candidate, branch ambiguity, detached HEAD, multi-root); older detected push kept when a newer one arrives; multi-root pipelines without a root are named. 124 unit tests. Phase 2 gate: automated checks pass; owner real-push check open. Next: Phase 3 (Kubernetes runtime) per plan.
UI: Expand All / Collapse All Groups in View Options (IDE expand/collapse shortcuts); collapsed groups remembered per project; "Related to your push" stays open. 124 unit tests.
UI: STEPS section hidden in pipeline details when the provider reports no structured steps (Fly); messages no longer mention steps. 124 unit tests.
PD-060 done (decision 56): Kubernetes spike against the approved dev namespace (docs/kubernetes-capability.md); read-only kubectl adapter with allowlist and explicit --context/--namespace, sign-in plugin PATH, typed errors; Settings › Kubernetes (read-only): off by default, kubectl path, context from kubeconfig, typed namespace, Check Access. Scope adds HTTPRoutes and Leases; Kubernetes shown only in pipeline details (owner). STEPS section hidden for Fly. 128 unit tests (+1 live, opt-in). Next: PD-061 pipeline → workload binding.
PD-061 done (decision 57): pipeline → environment → context/namespace/Deployment links with a required read-only Verify preview (UID, ready count, revision, containers, access), project-local storage, RUNTIME section in the pipeline detail tab (Link Workload…, edit, remove, copy kubectl command). 132 unit tests. Next: PD-062 Deployment/ReplicaSet/pod status model.
UI (decision 58): expired Fly session shows a full-page Sign in to Concourse state with Log In with Browser (user-clicked `fly -t T login -b`, 5-minute bound, Cancel, auto refresh on success), Copy command, Retry and Show last known status. Stream runner now kills the process immediately on cancel. 137 unit tests. Next: PD-062.
PD-062/063 done (decision 59): live Deployment/ReplicaSet/Pod status by ownership with selector-narrowed reads, health rules (ready/progressing/degraded/scaled down/unknown), optional routes/services/leases with TTL, polling only while the tab shows; RUNTIME cards with status pill, CI-vs-runtime notices, current/old pods, images/digests, unavailable reads. 152 unit tests, live snapshot verified. Next: PD-064 pod logs in the main editor.
PD-064/065 done (decision 60): pod logs (current live tail and previous instance, per container, exact pod UID identity, no auto-retry or pod switching, explicit "open current pod" when replaced, timestamps toggle, find, error-line jumps, Copy kubectl Command) and Kubernetes events (UID-matched Deployment/ReplicaSet/pod or pod scope, warning and reason filters, 15 s refresh while visible, stale/partial notices, retention note) in main-editor tabs, opened from RUNTIME cards. 156 unit tests, live logs/events verified. Next: PD-066 workload health notifications.
Link suggestions (decision 61): Deployments named like the pipeline in user-configured namespaces (pill input), environment from instance vars (`target`), prefill + Verify, Save stays manual, "Not this one" dismiss. Fixes (decision 62): Save after early click, clickable pod rows, Format JSON in pod logs, ⋮ icon ClassCastException, link persistence test. 160 unit tests; smoke 18 PNGs. RUNTIME moved to a bottom pane (decision 63). Next: PD-066.
Persistence fix (decision 64): workload links, favourites, subscriptions, repository links and dismissed suggestions schedule a project save at once, so a forced quit no longer loses them.
Link dialog (decision 65): namespace dropdown of configured namespaces (still editable) and an "Add in Settings…" link.
Pipelines view persistence (decision 66): sort, grouping and filter chips survive restarts (not search). Workload links confirmed surviving a sandbox restart (log: "loaded: 2 workload links"). 163 unit tests; smoke 18 PNGs.
Suggestions (decision 67): 7-character name prefix across all configured namespaces, environment ranks but no longer filters, top 5 + Show more; dividers between RUNTIME cards. Links survived another restart.
PD-066/067 done (decisions 68–69): per-link opt-in health notifications (bell on RUNTIME card / ⋮ menu), 60 s light background reads only for watched links, baseline + 2-read confirmation, once per episode, recovery, not-found/unreadable, All-mode rollout complete/scaled down/recreated, never claims a build. Synthetic scenario suite `WorkloadScenarioTest`. 173 unit tests; smoke 18 PNGs; verifyPlugin unchanged. Next: PD-068 (Phase 3 gate: allowlist audit, cluster load, docs).
PD-068 done (decision 70): whole-session allowlist audit test, polling budget asserted (tab 7.5 reads/min, bell 3/min, shared cache), live read timings/sizes recorded in kubernetes-capability.md, Settings text lists Services. 175 unit tests. Phase 3 gate: mapped Deployment readiness, exact pod logs/previous logs/events in the main editor, no writes, explicit scope, CI independent of runtime — met by automated checks; owner manual check of health balloons open. Packaging/publishing awaits owner approval.
RUNTIME sections (decision 71): TRAFFIC (HTTPRoutes with status, clickable hostnames, paths, Gateways), LEADER (lease holder, renewal, overdue warning), CONFIG (referenced ConfigMaps; click opens a read-only YAML tab with values, read by name only, never listed/stored). 178 unit tests; smoke 18 PNGs.
Pipeline detail layout (decision 72): two columns (Jobs | Recent builds); build-detail/steps pane removed; per-row logs/copy/browser icons; notes icon for logs. 178 unit tests, smoke 18 PNGs, verifyPlugin unchanged.
RUNTIME cards (decision 73): collapsed by default with chevron; "Logs of All Pods" opens one prefixed, followed stream by Deployment selector. Verified live against leas-ed-orchestrator (3 pods). 179 unit tests, smoke 19 PNGs, verifyPlugin unchanged, sandbox log clean.
Build actions and Secrets (decision 74): opt-in Trigger New Build / Rerun with Same Inputs / Abort with confirmation, exact-shape `FlyWrite` allowlist, rerun limited to the target's team; lease delete dropped by owner; CONFIG lists app Secrets, opened decoded read-only by name, never polled or cached. 185 unit tests, smoke 21 PNGs.
Terminal (decision 75): terminal icon on RUNTIME cards (kubectl get deployment -o wide) and pod rows/menu (kubectl exec -it … -- sh), typed into a new Terminal tab, never run; optional Terminal plugin dependency (Reworked Terminal API). 186 unit tests, smoke 21 PNGs, verifyPlugin compatible (30 experimental usages, 0 internal), sandbox log clean.
Summarise with AI (decision 76): opt-in, the user's own AI CLI (Copilot verified; Claude/Gemini/Codex/Custom presets), model optional with a Select… list, masked smart excerpt on stdin, no tools, empty temp cwd, consent per project, streamed Markdown tab (Stop/Regenerate/Copy/Show Sent Text) from failed build rows, build/pod log and events tabs. 202 unit tests, smoke 23 PNGs, verifyPlugin unchanged, live Copilot summary verified.
Settings tabs and Fly only (decisions 77, 78): settings split into Concourse / Monitoring / Kubernetes / AI Summary / Diagnostics tabs; the Demo data source, DEMO tag and Simulate Activity removed (synthetic provider kept for tests only); AI code blocks wrap. 202 unit tests, smoke 27 PNGs.
Branding (decision 79): Marketplace name "PipeDeck for Concourse CI", Concourse-first description, rotor logo (gradient plugin icon, monochrome tool window).
IDE 2025.1+ (decision 80): sinceBuild 251, Java 21 bytecode, Kotlin API 2.1, no default-method stubs, own AI icon, classic Terminal fallback; verifyPlugin compatible on IC 251, IC 252, IU 253, RD 262, IU 263 with 0 internal API; loads on IDEA Community 2025.1. 202 unit tests, smoke 27 PNGs.
Pause/check/pin and stuck explainer (decisions 83–84): `CiCommand` with exact `FlyWrite` shapes, Resources tab with check status/log/pin, "why is it stuck" notice with actions, paused job tag, pipeline pause in the header. 211 unit tests, smoke 12 tests (new `detail-stuck`, `detail-resources-420/900` PNGs), verifyPlugin compatible on all 5 IDEs.
Favourite star in one place: group header/section title for pipeline groups, after the name for single pipelines; card footers keep only the bell (decision 121, in 1.2.0). 310 tests, verifyPlugin exit 0 on all 5 IDEs.
Release 1.2.0 (20 Dec 2026): everything since 1.1.0 (decisions 89–121) folded into 1.2.0; tagged `v1.2.0`, published by the release workflow.
Go to Concourse Pipeline or Job (decision 85): Navigate menu action with filterable chooser over cached state. 214 unit tests, smoke 13 tests (new `goto-pipeline-520` PNG), verifyPlugin compatible on all 5 IDEs, no new deprecated usages.
Build commits (decision 86): opt-in read-only Concourse API client (flyrc token, same-server only, GET allowlist, no redirects), commit tag and author/subject on build rows, copy/open commit. Verified live on runway. 218 unit tests (+2 live, skipped by default), smoke 14 tests (new `detail-commits-900` PNG), verifyPlugin compatible on all 5 IDEs, no new deprecated usages.
Flicker fix: pending build no longer reloads history every refresh (`historyIsBehind`, `HistoryRefreshTest`), in-place row updates, notice uses `WrappingText`; resize smoke check. 236 tests (2 live skipped).
Follow Output fix (decision 96): stop only on real user input, not on head trimming at the line cap. 261 tests, verifyPlugin compatible on all 5 IDEs.
Fix: started builds no longer shown as Pending from the cached job list. 262 tests, verifyPlugin compatible on all 5 IDEs.
Busy pipelines re-read job lists every minute (decision 97). 263 tests, verifyPlugin compatible on all 5 IDEs.
One build status rule, `BuildProgress` (decision 98). 266 tests, verifyPlugin compatible on all 5 IDEs.
Pods tab (decision 99). 270 tests, verifyPlugin compatible on all 5 IDEs.
Details column refinements (decision 100). 270 tests, verifyPlugin compatible on all 5 IDEs.
Fix: running pipeline rows lead with the running build, not an earlier failure. 271 tests.
Fix: mouse wheel scrolls logs again. 271 tests.
Log outline and full log on disk (decision 101). 278 tests, verifyPlugin compatible on all 5 IDEs.
Environment locks, leader tag and CI lock hints (decision 102). 283 tests, verifyPlugin compatible on all 5 IDEs.
Notification batching over time (decision 103). 285 tests, verifyPlugin compatible on all 5 IDEs.
Compare builds (decision 104). 290 tests, verifyPlugin compatible on all 5 IDEs.
Consistent empty, loading and error states (decision 105). 292 tests, verifyPlugin compatible on all 5 IDEs.
Pull request links (decision 106). 297 tests, verifyPlugin compatible on all 5 IDEs.
Release 1.2.0 prepared (decisions 89–106), not published: version 1.2.0, CHANGELOG section, Marketplace change notes. 297 tests, verifyPlugin compatible on all 5 IDEs; `build/distributions/pipedeck-1.2.0.zip`.
Redundancy cleanup (decision 107). 297 tests, verifyPlugin compatible on all 5 IDEs.
Decision 107 folded into 1.2.0 (CHANGELOG Improved, change notes); still not tagged.
Paste a token to sign in (decision 108). 300 tests, verifyPlugin compatible on all 5 IDEs.
Decision 108 folded into 1.2.0; still not tagged.
Sign-in done elsewhere noticed; paste diagnostics (decision 109, in 1.2.0). 300 tests, verifyPlugin compatible on all 5 IDEs.
Paste Token in the banner and before sign-in (decision 110, in 1.2.0). 300 tests, verifyPlugin compatible on all 5 IDEs.
Browse for executables (decision 111, in 1.2.0). 300 tests, verifyPlugin compatible on all 5 IDEs.
Parallel jobs bracket (decision 112, in 1.2.0). 303 tests, verifyPlugin compatible on all 5 IDEs.
Jobs as a simple graph (decision 113, replaces the bracket, in 1.2.0). 304 tests, verifyPlugin compatible on all 5 IDEs.
Cards layout for the Pipelines list (decision 114, in 1.2.0). 305 tests, verifyPlugin compatible on all 5 IDEs.
Favourites load their job lists first; "loading jobs…" instead of "no jobs" (decision 115, in 1.2.0). 306 tests, verifyPlugin compatible on all 5 IDEs.
Refresh buttons turn while refreshing (decision 116, in 1.2.0). 306 tests, verifyPlugin compatible on all 5 IDEs.
Concourse order sort and tiebreak (decision 117, in 1.2.0). 307 tests, verifyPlugin compatible on all 5 IDEs.
Amber environment pills (decision 118, in 1.2.0). 307 tests, verifyPlugin compatible on all 5 IDEs.
Collapsed groups by default, Concourse order inside groups (decision 119, in 1.2.0). 308 tests, verifyPlugin compatible on all 5 IDEs.
Colour is for status: monochrome outlined chips, outlined status pills, muted job lead, badge collapse fix (decision 120, in 1.2.0). 309 tests, verifyPlugin compatible on all 5 IDEs.
Filter by last commit author, "Last commit by" label (decision 122, unreleased). 300 unit and 18 smoke tests; verifyPlugin compatible on Rider and IntelliJ IDEA 263 only (2025.1–2025.3 not run: low disk space).
