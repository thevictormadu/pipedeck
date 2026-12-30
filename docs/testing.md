# Testing

## Commands (run from `pipedeck/`)
```
./gradlew test                 # 46 unit tests (pure logic), against local Rider
./gradlew test -Ppipedeck.ideDir="/Applications/IntelliJ IDEA.app"   # also runs the platform smoke test
./gradlew buildPlugin          # build/distributions/pipedeck-0.1.0-SNAPSHOT.zip
./gradlew verifyPlugin         # plugin verifier vs. Rider 262
./gradlew runIde               # sandbox Rider with the plugin
```

## CI (decision 88)
GitHub Actions `ci.yml` runs `./gradlew test buildPlugin verifyPlugin --no-configuration-cache` on Ubuntu under `xvfb-run` against downloaded IU 2026.2.2 (no local IDE; 2026.3 bytecode fails the verifier on older IDEs), including the platform smoke tests. Simulated locally with `-Ppipedeck.ideDir=/nonexistent`: 241 tests, 0 failed, 2 skipped. `release.yml` repeats this before `publishPlugin` on a `vX.Y.Z` tag.

## Automated (last run: all green)
- Unit (96): several teams (argv, one failing team, membership check), team filter, searchable facets, performance (PD-036, synthetic large team), log reconnect (replay de-duplication, mismatch reload, no retry on auth, bounded retries, progress resets budget), real-process watcher killed on close and on project scope cancel, resumed stream through fake fly; Concourse link builder (verified route, encoding, no guessed links), notification coalescing; favourites match every instance of a pipeline; end-to-end fake `fly` script through real processes (healthy, auth, offline, malformed, oversized, missing; read-only argv), idle-pipeline background loading; Fly log stream mapping (exit 201 is a complete log, auth/offline diagnostics, launch failure), `watch` argv and mode; refresh policy (visibility, subscriptions, backoff bounds, jitter), last-known cache (round trip incl. typed/null vars, scope isolation, corrupt file, no secrets); Fly JSON parsing (typed vars, nulls, unknown shapes, skipped entries), instance-ref quoting and server identity, snapshot building (exact vs feed-only jobs, completed status wins, check builds ignored, No recent activity), Fly provider (read-only argv, first load vs incremental page, gap catch-up, jobs re-use, auth failure vs enrichment warning, job history, exact pipeline); Fly command runner with fake executables (literal argv, separate streams, timeout/cancel kill the process tree, output limit, stream decode and cancel), Fly error classification and redaction, executable resolution, `fly targets`/`userinfo` parsing, connection preflight (missing/expired target, rejected session, team access; no login/sync ever run); row presentation (job states, running/failed build, grouping, middle ellipsis), identity/instance vars, status normalisation, pipeline aggregation, inbox reducer (baseline, dedupe, unread transitions, retention, scope), filters, log buffer (ANSI, partial chunks, CRLF, caps, UTF-8, epoch), log search (case, regex, invalid, time-bounded), fake provider (scenarios, determinism, large).
- Platform smoke (3): opening the same log twice yields one main-editor tab; a failed build's log tab writes its lines into the viewer and paints at 420/900px (`log-*`); the detail panel loads a job's builds and the detail panels (plain and instanced pipeline) paint at 320 and 900px and the list at 320/600px (one chip row, "More" when narrow) without exceptions; snapshots: `detail-*`, `instanced-*`, `list-320/600` (add `-Ppipedeck.snapshotDir=/tmp/shots` to save PNGs). Settings tabs paint at 600/800px (`settings-*`); every settings text ends inside 800px and, with all status comments filled with long text, the page's preferred width stays ≤ 800px (decision 82). Passes on IDEA 2026.3 only; **cannot run on Rider** (backend needs a Solution), so it is excluded from default runs.
- `runIde` on Rider: IDE started, plugin loaded, no ERROR lines in idea.log. This does not exercise the UI.

- Commands, resources and stuck explainer (decisions 83–84): `FlyListingTest` (exact write shapes incl. refused `--all/--async/-f/-c`, pause/check/pin argv, pin/unpin refused for other teams, resources parsing never exposes the check `plan`, check-build log key, job inputs/paused, version pin field), `StuckExplainerTest` (paused, failing/unchecked/pinned inputs, pending causes), smoke `testDetailExplainsStuckJobAndListsResources` (failing check first, notice, pause updates the notice; `detail-stuck-900`, `detail-resources-420/900`).
- Go to Pipeline/Job (decision 85): `GotoTargetTest` (blank lists all, `pay/dep` and word-start matching, pipeline ranks before its jobs), smoke `testGotoPipelineIsInNavigateMenuAndFilters` (registered in `GoToTargetEx`, typing filters the chooser; `goto-pipeline-520`).

## Build commits (decision 86)
- `ConcourseApiTest`: flyrc parsing (quoted keys, token hidden in `toString`), GET allowlist and headers, refusals (insecure, non-bearer, user info, other server, redirects), input ranking and metadata, 401 → AUTH_EXPIRED.
- `ConcourseApiLiveTest` (read-only, skipped unless set): `./gradlew test --tests '*ConcourseApiLiveTest*' -Ppipedeck.liveBuild=TARGET/PIPELINE_ID/BUILD_ID` (passed with runway).
- Smoke `testBuildRowsShowTheirCommitWhenTurnedOn` renders `detail-commits-900`.

## Namespace discovery (decision 87)
- `NamespaceDiscoveryTest`: seed → parent → siblings, one level up, each namespace read once, by-name argv only; one namespace without HNC does not fail the rest; no HNC = one read and fallback; 300-namespace cap; tree and listing freshness (24 h/12 h, failures 1 h, linking a discovered namespace does not rediscover); exact-name rule incl. the `team_app` tail.
- `KubeSafetyAuditTest` now includes discovery (hierarchy read by name only).
- Manual: Settings › Kubernetes shows "Found N namespaces under P via HNC"; Rediscover now shows progress; a pipeline whose Deployment has its exact name gets an "auto" card and one balloon; Remove Link is not undone on the next scan.

## NOT automated (manual checklist for Rider sandbox)
1. Open the PipeDeck tool window (right stripe): a single "Pipelines" tab (no separate Inbox/Favourites) with search and filter chips: All▾ (All/Favourites/Subscribed/Unread), Status▾, Updated▾, Sort▾ (default Recently updated, which makes it behave like an inbox: unread pipelines are bold with a dot).
2. Click a pipeline row (it is marked read): a pipeline tab opens **inside the tool window**, not the editor; click the same pipeline again: same tab is focused. Open a second pipeline: two tabs. Each detail tab has a close "x" on the tab and a "Close" link in its header.
3. In a failed build, use "Jump to first failed step", then "View logs": a read-only tab opens in the **main editor**; repeating focuses it.
4. In the log: Follow toggle, scroll up (stops following, "N new lines" link), search (Aa/regex), next/prev error, Stop stream, Save (confirmation), notification-service log simulates a disconnect.
5. Resize tool window to ~300px: no horizontal scrolling; Light and Dark themes; keyboard (Tab, Enter, Space on bell).
6. Title actions Pause and Refresh. Error banners (auth expired, CLI missing, offline) are covered by `FakeProviderTest` scenarios and the Fly checks below.

### Pipelines list rows (manual)
- Rows at 280–360px: name shortens in the middle, tags disappear first, time and bell stay aligned.
- Failed row: red pill, left accent strip, "job #N · step: X" lead text; job marks show a cross.
- Running row: elapsed time updates within ~5s; "+N more" when several jobs run.
- Bell hidden on unsubscribed rows until hover/selection; filled blue when subscribed; Space and bell click toggle the subscription; favourites via the row menu.
- Group by Pipeline: the group header star shows on hover and stays filled when favourite; clicking it toggles the favourite without collapsing the group; Space on a selected header toggles it; Favourites scope then lists every instance of that pipeline, including new ones. Ungrouped favourite rows show a small star after the name. Detail toolbar says "Add/Remove Pipeline from Favourites". Old per-instance favourites become pipeline favourites after a refresh.
- Group: Status/Team shows headers that are skipped by arrow keys and ignore clicks.
- Settings › Appearance › Compact list switches to one-line rows immediately.

### Detail view checklist (manual, Rider)
- Open a failing pipeline: failed job and its latest build are preselected; header shows pill + summary.
- Close the tab with its ✕; reopen it from the list (one tab per pipeline).
- Two columns: Jobs | RECENT BUILDS (job name beside the heading). No third build/steps pane.
- Each build row shows, on its second line right-aligned under the age: logs (notes icon), copy build ID, open in browser (Fly only). Each icon has a hover highlight and tooltip; right-click offers the same; Space opens logs.
- Narrow the tool window (<520px): jobs stack above the builds and fit their rows; dragging the divider sticks.
- Running build: elapsed time updates every ~5s.

### Instance groups checklist
- checkout-api shows a header "6 · 1 running · 2 failing"; click/Enter/Left/Right collapse and expand it.
- Collapse it, make a member fail → the group auto-expands.
- Phase / Env / PR facet chips filter members; "Reset filters" clears them.
- Detail shows the Recent builds column at every width; chips appear under the title.

### Log tab checklist
- Header: status pill, pipeline link (opens the detail tab), build title, chips; meta "took … · age · state · N lines".
- Failed builds show a red banner "Failed at <step> · N error lines" with First/Next error links.
- Error lines are red, with a gutter bar and scrollbar marks; line numbers shown.
- ⌘F / the Find toolbar button opens the platform find bar (case, regex, match count).

### Project and branch focus (manual)
- [ ] With no links, This project shows "No pipelines are linked to this project yet" and a working "Link pipelines…" link.
- [ ] Row and group-header menus link/unlink; the dialog keeps unavailable links and saves branches.
- [ ] After linking, a reopened tool window starts on This project.
- [ ] My branch shows the checked-out branch, follows a checkout, and is cleared when leaving This project.
- [ ] With the Git plugin disabled, PipeDeck loads and My branch is hidden.

### Fly connection (manual, PD-022; read-only)
- [ ] Settings | Tools | PipeDeck › Concourse: no data source choice; the Fly fields are always shown (demo data removed, decision 78).
- [ ] Fly executable comment shows the detected path; a wrong path makes Test Connection report "Fly CLI not found".
- [ ] Target list matches `fly targets`; the line below shows team, host and session expiry (red when expired).
- [ ] Test Connection with a valid session: "Connected as …, team …". With an expired session: Authentication expired + `fly -t TARGET login`.
- [ ] Team set to one you are not in: "Not authorised" listing your teams.
- [ ] Apply with Fly: the list empties and the banner explains the state (connected note, or error with copyable command, Open settings, Retry).

### Fly listing (manual, PD-023/024; read-only)
- [ ] With Fly selected, the list shows the team's pipelines (archived excluded) and instances group under their pipeline.
- [ ] Statuses match the Concourse UI for a few pipelines, including one running and one failed.
- [ ] Pipelines with no builds in 7 days show "No recent activity"; paused pipelines are marked.
- [ ] A banner "Loading job details: N more…" may appear for a few refreshes on a large team and then clears.
- [ ] Opening an instanced pipeline (e.g. a PR instance) lists all its jobs; the build dropdown/column shows history.
- [ ] View Logs on a finished failed build: whole log (colours stripped, CRLF handled), state Completed, "Historical".
- [ ] View Logs on a running build: "Live", lines arrive as the build runs, ends Completed when it finishes.
- [ ] Stop / close the tab: `ps aux | grep "fly.*watch"` shows no leftover process; the build keeps running in Concourse.
- [ ] With an expired login: the log tab says Authentication expired with `fly -t X login`.
- [ ] With an expired login the Pipelines tab shows the full-page Sign in to Concourse state; Log In with Browser opens the Concourse sign-in page, shows "Waiting…" with Cancel/Open again, and after signing in the list returns without pressing Retry. Show last known status returns to the stale list with a compact banner.

### Refresh and last-known status (manual, PD-025)
- [ ] Restart the IDE with Fly selected: the list appears at once with "Last known status from HH:MM (previous session). Refreshing…"; the note disappears after the first refresh; no notifications for old changes.
- [ ] Disconnect the network: the banner says "Showing data from HH:MM. Refresh failed: Server unreachable"; rows stay; retries slow down.
- [ ] Hide the tool window for a minute and show it again: it refreshes immediately.
- [ ] Switching target/team never shows the other scope's cached pipelines.

## Phase 1B gate measurements (runway, read-only, 17 Dec 2026)

- Steady state: 2 `fly` processes per 30 s refresh (`pipelines --json`, `builds --current-team -c 300 --json`), each well under a second; never more than 3 at once (runner limit).
- Startup: background `fly jobs -p` for active then idle pipelines, at most 24 + 12 per refresh; in a 2.5 minute window 50 distinct pipelines were fetched, none twice, tapering to zero within about 8 minutes of start.
- No `fly watch` left after closing log tabs; only read-only subcommands observed (`pipelines`, `builds`, `jobs`, `watch`).
- Target isolation: provider state, cache file and missing favourites are keyed by data source, target and team; switching target/team resets the provider scope (code + unit tests; no second target approved for a live check).
- Version warning: `fly watch` prints the sync hint with the absolute executable path; it was being reported as "Disconnected: Unexpected error" on complete logs. Fixed and covered by a unit test.

## Phase 1C checklist (links, notifications)

- Fly mode: row menu "Open in Browser", detail toolbar "Open Pipeline in Browser", job menu "Open Job in Browser", globe on each build row, and log toolbar "Open Build in Browser" open the matching Concourse page (instance vars preserved). Demo mode: none of these appear.
- Subscribe to a pipeline; when several of its jobs fail in one refresh, one balloon lists them; with more than 3 pipelines changing at once, one summary balloon with "Show pipelines". Restarting the IDE does not re-notify old failures.
- Logs: open a running build's log, turn the VPN off for a few seconds and back on: the meta line shows "Reconnecting…", then continues with no duplicated lines. With an expired login it stops with the login command and no retries. Closing the tab or the project leaves no `fly watch` process (`ps aux | grep "fly.*watch"`). Demo: notification-service's running build drops once and resumes.


## PD-036 performance (synthetic, `PerformanceTest`, laptop, fake runner)
| Measure | Result | Budget |
|---|---|---|
| First refresh, 2,000 pipelines / 5,000 feed builds | 76 ms, 28 fly runs (feed capped at 5,000; 1,976 pipelines' jobs deferred) | < 2 s, bounded runs |
| Next refresh | 20 ms, 26 fly runs | < 1 s |
| Filter + sort 2,000 rows | 2 ms | < 100 ms |
| Inbox observe + reduce | 1 ms, 200 items kept | < 100 ms |
| Last-known cache | save 24 ms, load 10 ms, 893 KB | < 500 ms, < 5 MB |
| Log ingest 30 MB | ~750 ms (~40 MB/s), 50,000 lines kept | > 5 MB/s, capped |
| Reconnect replay skip 30 MB | 120 ms | < 2 s |

Fly process counts per refresh stay bounded by the per-refresh job limits; real-server counts are in the Phase 1B gate section. No polling or limit changes needed.

## Multi-team checklist (sandbox)
- Settings › Teams › Choose…: lists your teams; pick two, Test Connection names both.
- List shows the Team filter, team on headers/rows; Group by Team works; a pipeline opens with logs from the second team.
- Target filter lists real values; typing narrows the popup. View Options sits at the right of the filter bar.

## PD-044 end-to-end review (17 Dec 2026)
| Area | Result |
|---|---|
| Platform theme | Dark (Rider sandbox, owner screenshots) and light (offscreen smoke PNGs) inspected; status colours follow Concourse (decision 44). Detail action-row icons fixed (they stretched in BoxLayout). |
| Tool-window navigation | Smoke test: list → detail tab → build → log editor; closable detail tabs; owner verified in sandbox (Phase 1A/1C). |
| Read-only safety | Allowlist enforced in `FlyCli` (`onlyReadOnlyFlyCommandsAreLaunched`); no `fly curl`/login/sync. |
| Auth handling | Typed AUTH_EXPIRED/TARGET_MISSING/CLI_MISSING with copyable hints (`failuresAreTypedWithCopyableHints`); session failures fail the refresh, keep last-known data. |
| Stale/unknown | Demo scenarios (stale, partial, auth, CLI missing) and the last-known cache; unknown statuses map to UNKNOWN. |
| Diagnostics redaction | `errorsAndReportsAreRedacted`: URL credentials/paths/queries and bearer tokens removed; capability report hides identities by default. The plugin writes nothing to idea.log itself. |
| Installer/verification | `buildPlugin` → `pipedeck-0.1.0-beta.1.zip`; `verifyPlugin` compatible on RD-262 and IU-263 (see compatibility.md). Sandbox: no new errors. |
| Not covered | Manual ZIP install via "Install Plugin from Disk" in a non-sandbox IDE (owner step); Windows/Linux. |

Unit tests: 98.

## PD-050 Git facts adapter (17 Dec 2026)
`RepoTest` (pure): SSH/HTTPS/ssh://git:// remotes of one repository normalise to the same `RepoId`; tokens/users/ports/`.git`/`www.` removed; local paths, `file://` and Windows paths rejected; forks differ; monorepo sub-groups kept. Push state: PUSHED only when HEAD equals the upstream branch as last fetched; DIFFERS/NO_UPSTREAM/DETACHED/UNKNOWN otherwise. Change diff: multi-root (only the changed root reports), branch switch, detached HEAD (never "pushed"), commit-then-push, roots added/removed.
Adapter (`ProjectBranches.states`) reads only public Git4Idea API (verifier clean on RD-262 and IU-263). Unit tests: 103.

## PD-051 Pipeline bindings (17 Dec 2026)
- `commitWebUrlsGiveTheRepository`: GitHub `/commit/`, GitLab `/-/commit/`, Bitbucket `/commits/` URLs give the repository; other URLs give nothing.
- `bindingSuggestionsOnlyWhenUnambiguous`: repository match picks resource and root; two roots with one remote leave the root unset; forks, two matching resources or two unknown resources suggest nothing; a lone Git resource is suggested.
- `gitResourcesComeFromReadOnlyResourceCommands` (real process, fake `fly`): only `git` resources, repository/branch from the newest version, `-r P/R`, same team scoping as the listing; dates parsed from `yyyy-MM-dd HH:mm:ss Z`; versions without metadata tolerated.
- Allowlist test updated (8 subcommands). Unit tests: 106. Manual: Link Pipelines dialog in the sandbox (owner).

## Project pipeline discovery (decision 51)
`DiscoveryTest`: name shortlist (same name, team prefix, containment, short names rejected, ordering); verification needs the same repository and prefers the checked-out branch, per-instance pipelines get no branch; the quick check calls Fly only for shortlisted, unlinked pipelines and runs once per scope; the full scan skips already-checked pipelines; no remotes = no calls; Cancel stops the scan with at most 2 calls in flight. `monorepoSubprojectsAreShortlistedToo`: sub-project folders with build files (build file in the folder or one level down; generic and hidden folders ignored) add pipelines to the shortlist. Unit tests: 111. Manual (owner): open a project whose remote a pipeline fetches and check the banner.

## PD-052/053 Following a push (decision 52)
`CommitTrackerTest`: target selection (root binding, single-root fallback, PR and other-branch instances skipped, unbound pipelines listed); spec acceptance example A vs B (build in A's window CANDIDATE; after B detected, before A detected, other pipeline, no start time: none; reported revision gives EXACT or none); already-known commit has no window; resource on another branch = not followed; Fly failure keeps waiting with a note; waiting stops at the deadline with no further polls, Cancel, newer push replaces older. `RepoTest`: a pull is not a push. Unit tests: 115. Manual (owner): push from the sandbox project and watch the banner.

## PD-054 Related to your push (decision 53)
`CommitTrackerTest.relatedBuildsComeOnlyFromDetectionWindows`: only builds that started in the detection window are related, one per job, unrelated pipelines and waiting tracks give nothing, a build after a newer version is excluded while the job's earlier candidate remains. Unit tests: 116. Manual (owner): push from the sandbox project; after Concourse detects the commit, the "Related to your push" group appears in This project and the rows say "possibly related".

## PD-055 Push notifications and source links (decision 54)
`CommitTrackerTest.relatedNotificationsNeverClaimTheCommitWithoutExactEvidence`: candidate wording says "Possibly related" and why; "Your changes built" only for EXACT; only finished builds, once. `SourceLinksTest`: .NET, Python, MSBuild, Go and `file://` locations found; URLs, bare names and over-long lines ignored; container paths map by longest existing suffix; same path in two roots, `..`, missing files and bare names are not linked. Unit tests: 119. Manual (owner): open a failed .NET build log whose stack trace mentions a project file and click the location (or F4 at the caret); after a push, wait for the "Possibly related" balloon.

## PD-056 Phase 2 validation (decision 55)
`Phase2ScenarioTest` runs the whole chain (RepoChanges → CommitTargets → CommitTracker.update → RelatedBuilds → RelatedNotifications): spec A vs B with an unrelated #144 (local commit is not a push; #142 candidate for A, #143 for B, #144 never; notifications say "Possibly related", once); exact evidence matches only its revision; branch ambiguity (only the instance for the pushed branch, resource on another branch reported, no candidates from it, detached HEAD not followed); multi-root (only the pushed root; pipeline without a root named); a newer push keeps a detected older push and replaces a waiting one. Unit tests: 124.

Owner checks to close the Phase 2 gate: push a commit from the sandbox project to a branch a linked pipeline builds; see the banner go from waiting to detected, the "Related to your push" group, and a "Possibly related" balloon when the build finishes; push to a branch no linked pipeline builds and see "not followed".


## PD-060 Kubernetes capability (decision 56)
`KubectlTest`: the allowlist refuses writes, `exec`, `port-forward`, Secrets/ConfigMaps, `-A`, `-w`, `--raw`, YAML, `config use-context/set-context/view`, `--kubeconfig`, missing context or namespace, bad namespaces and flag-like names (no process started); every cluster command starts with `--context C --namespace N`; the child PATH starts with kubectl's folder and includes Homebrew; real kubectl 1.36 messages classify as context missing, not found, unsupported type, no previous log, forbidden, unreachable (klog), sign-in plugin missing, unauthorised and timeout; a cluster-level failure stops the access check after one call; forbidden/unsupported optional resources still leave the namespace usable. Unit tests: 128.
`KubectlLiveTest` (only with `-Ppipedeck.kubeScope=CONTEXT/NAMESPACE`, owner-approved): real runner and kubelogin; server v1.36.5, all six resource types readable, 3.2 s. Manual (owner): Settings › PipeDeck › Kubernetes (read-only) → enable, choose the context, type the namespace, Check Access.

## PD-061 Workload links (decision 57)
`WorkloadBindingTest`: Deployment facts (UID, desired/ready with omitted zero, revision, containers, selector) from synthetic JSON; verification reads exactly the chosen Deployment with explicit scope, then ReplicaSets/Pods/Events; forbidden Events still verifies, forbidden Pods does not; not found names namespace and context; no selector refused; flag-like names never start a process; Deployment list sorted. Store: round trip with and without optional fields, corrupt entries (bad namespace, flag-like name) dropped, duplicates per pipeline refused, same workload from another pipeline allowed, edit by id. Unit tests: 132. `KubectlLiveTest` (opt-in) also lists and verifies the real Deployment in the approved namespace.
Manual (owner): enable Kubernetes in settings, open a pipeline tab → RUNTIME → Link Workload…, List Deployments, Verify, Save; edit and remove from the ⋮ menu.
- Fly login (decision 58), `FlyLoginTest` through a real process and fake `fly`: exact argv `-t T login -b`, sign-in URL reported, failure classified without echoing stderr, abandoned login times out and the process is killed promptly (stream-runner cancel fix), flag-like/blank targets refused before any process starts. 137 unit tests. Smoke adds login-320/600 snapshots (11 PNGs).

## PD-062/063 Live workload status (decision 59)
`WorkloadStatusTest` (synthetic JSON): ready; rolling update (current vs old pods, progressing); 2/3 ready degraded; CrashLoopBackOff and ImagePullBackOff; old-revision problems ignored; ProgressDeadlineExceeded; scaled down and scaling; generation not observed; pods forbidden → health from the Deployment alone plus a notice, never "0 pods"; ownership by owner UID not name; recreated UID; routes → services → pods and leases matching; monitor fetch with forbidden pods and unsupported HTTPRoutes (not asked again after the TTL), NotFound message; selector allowlist validation. 152 unit tests.
`KubectlLiveTest` (opt-in) also fetches a live snapshot of the approved Deployment: READY, 3/3, 3 pods, no unavailable reads, 2.9 s.
Smoke adds `workloads-320/900` (ready, rolling, degraded, pods forbidden, not signed in), 13 PNGs; notices wrap instead of clipping (`WrappingText`).
Manual (owner): enable Kubernetes, open a pipeline with a linked workload → RUNTIME shows the status pill, summary and pods; Refresh; hover a pod for containers/digests.

## PD-064/065 Pod logs and events (decision 60)
`KubectlTest`: logs argv for follow (no request timeout, `--tail`, `-c`, `--timestamps`) and previous (with timeout), all within the allowlist; flag-like pod name never starts a process; previous+follow refused; endings: no previous container and pod gone are explained (Unavailable), output then error is Disconnected and not retryable, exit 0 is Completed.
`WorkloadStatusTest`: events matched by UID for Deployment scope (Deployment, owned ReplicaSet and pod included; same-name recreated pod, name-prefix pod and another Deployment in the namespace excluded) and pod scope; count/first/last seen/source parsed; forbidden Pods → partial result with the Deployment's events; forbidden Events → failure, not "no events". 156 unit tests.
`KubectlLiveTest` (opt-in): previous logs of an unrestarted container → "has not restarted" (no process left behind); follow tail of 20 lines for 4 s then cancelled (no kubectl process remains); Deployment events: 15 objects, 0 events in the retention window, 3.5 s. Log content is not printed.
Smoke adds `pod-log-420/1000` and `events-420/1000` (synthetic, no cluster), 17 PNGs.
Manual (owner): open a pipeline with a linked workload → click a pod → Logs (live tail, Follow/Stop/Reconnect, Timestamps), Previous Logs (message when not restarted), Pod Events; "Events" link → Deployment events with Warnings only and Reason filters.

## Link suggestions and fixes (decisions 61, 62)
`WorkloadBindingTest`: suggestions need the same name and the instance environment (`stable-it` vs `stable-it-nft`, prefix matches, no env var, no fuzzy matches); namespaces parsed strictly; Deployment listings cached per namespace for 5 minutes with failures kept, all commands within the allowlist.
`LogTest`: JSON detection (≥ 1/3 strict JSON, timestamp prefix) and pretty-printing; `[INFO] …`, `{name} …`, `[1, abc]` and truncated JSON stay unchanged.
Smoke: `namespace-pills-460` (Enter adds, invalid stays with reason, duplicates ignored, typed-but-uncommitted value counted on Apply); `pod-log-json-1000` (document content asserted); Save re-enabled after an early Save; card icon buttons and pod "Logs" link anchor their popups (ClassCastException regression); workload links survive XML save/reload.
`KubectlLiveTest` (opt-in) also ranks real Deployments: `leas-ed-orchestrator` with `target: stable-it` → score 130 in `cp-olympus-leasedo-stable-it`.
Manual (owner): Settings › Kubernetes › add namespaces as pills; open the `leas-ed-orchestrator` CD stable-it tab → suggestion → Link… → verified → Save; restart → link still there; pod row "Logs ▾"; JSON log → Format JSON.

## PD-066/067 Workload health notifications and scenarios (decisions 68–69)
`WorkloadScenarioTest` (scripted fake kubectl, one step per poll, through `WorkloadMonitor.fetch(light)` → health → `WorkloadAlerts`):
- Rolling update: quiet in Failures mode. In All mode, "rollout complete" carries the revision and the not-verified disclaimer.
- 2/3 ready: not reported after one poll, reported once after two, then "ready again".
- ImagePullBackOff and CrashLoopBackOff: the alert names the pod, its reason and its restarts.
- A problem already present at the baseline is not announced.
- Forbidden pods: still ready, no alert. A forbidden Deployment is reported once, then recovers.
- Timeouts: ignored.
- A replaced pod: quiet. A deleted Deployment is reported once. A recreated UID is reported in All mode and ends the not-found episode.
- A sidecar in CrashLoopBackOff degrades its pod.
- Notifications Off: no alerts.
- Light reads skip routes, services and leases and stay inside the allowlist.
- The `onSnapshot` hook fires once per real read; fresh observations are reused.

173 unit tests.

Manual (owner): with Kubernetes on, click the bell on a RUNTIME card. Scale the Deployment or break its image in the dev namespace, wait about 2 minutes, and expect one balloon. Restore it and expect "ready again".

## PD-068 Safety audit and load (decision 70)
`KubeSafetyAuditTest`:
- Every Kubernetes feature runs through a recording kubectl. The test checks that:
  - only `version`, `config get-contexts`, `get` and `logs` are used;
  - exactly the 7 allowlisted resources are read;
  - every command passes `KubeReadOnly.allows`;
  - every command has an explicit context and namespace;
  - every bounded call has a timeout;
  - there is no watch, `-A`, `--raw`, `exec`, `auth` or secrets.
- Polling budget over 10 virtual minutes (75 reads with the tab open, 30 with background watching, 75 with both).

Live read timings and sizes are recorded in `kubernetes-capability.md`. 175 unit tests.

## Traffic, leader and config (decision 71)
- `WorkloadStatusTest`:
  - route paths, Gateways, Accepted/ResolvedRefs and the problem text;
  - lease duration and the overdue rule;
  - ConfigMap references from env, envFrom, volumes, projected volumes and init containers. Secrets are ignored, optional is detected, invalid names are dropped;
  - a ConfigMap is read by name with explicit scope and rendered as exact YAML: block scalars with strip/clip/keep chomping and an indentation indicator, quoted odd keys, binaryData size only and never base64;
  - not-found message; a flag-like name never starts a process.
- `KubectlTest`: ConfigMaps by name are allowed; a ConfigMap list or selector is refused. Check Access never lists them.
- `KubeSafetyAuditTest`: the whole-session audit now covers ConfigMaps (by name only).
- Smoke workloads PNG shows TRAFFIC, LEADER and CONFIG.

178 unit tests.

## Collapsible cards and all-pods logs (decision 73)
- `KubectlTest`: selector logs allowed only with `-c` and `--tail`; `--prefix`/`--max-log-requests` only in selector mode; selector with `--previous` refused.
- `LogTest`: pod prefix is skipped before JSON parsing.
- Smoke: `workloads-collapsed-900.png` shows header, summary and warning only (removed with decision 100; the details column is always open).
- Manual: chevron/title toggles; notes icon opens "NAME · all pods" with lines from every pod; Reconnect re-reads pods.

179 unit tests.

## Build actions and app Secrets (decision 74)
- `FlyListingTest`:
  - the `FlyWrite` allowlist accepts only the exact trigger, rerun and abort shapes (no `--watch`, `--force`, ID-only abort or `--team` on rerun), and `ReadOnly` refuses them;
  - the exact argv for each command; `--team` for another team; the other-team rerun is refused without running Fly;
  - "Started #N" / "Abort requested" outcomes; failures are not retried; `disable_manual_trigger` is parsed.
- `FakeProviderTest`: demo trigger adds a pending build, abort sets aborted, and a finished build cannot be aborted.
- `WorkloadStatusTest`: Secret refs from env/envFrom/volumes/projected (no imagePullSecrets); Secrets are read by name and decoded, binary values are shown by size, and base64 never appears.
- `KubectlTest`: `get secrets NAME` is allowed; listing, selector or a lease delete is refused.
- `KubeSafetyAuditTest`: only the explicit open reads a Secret; polling never does.
- Smoke: `detail-actions-*.png` (build actions enabled); `workloads-*.png` lists `web-creds` under CONFIG.
- Manual: enable Build Actions; on a real target Trigger/Rerun/Abort ask first and update the list; clicking a Secret opens decoded values.

185 unit tests.

## Terminal (decision 75)
- `KubectlTest`: typed commands carry `--context`/`-n`, use a custom kubectl path, and shell-quote unsafe values.
- verifyPlugin: Terminal frontend classes resolve on RD 262 and IU 263 (experimental API, no internal API).
- Manual: the terminal icon on a card opens "kubectl · NAME" with `get deployment … -o wide` at the prompt, not run; the pod icon or menu types `exec -it … -- sh`; with the Terminal plugin disabled the icons are hidden.

186 unit tests.

## Summarise with AI (decision 76)
- `AiSummaryTest`:
  - Copilot argv has no tools, no `-p` and no `--model` when the model is empty; other presets and Custom templates drop the model flag when it is empty; flag-like model names are refused.
  - Redaction corpus (10 credential shapes masked; paths, SHAs and ordinary errors untouched).
  - Excerpt windows, tail, omission markers and byte budget; masking happens before the cut.
  - A log cannot close the untrusted section.
  - Markdown escapes HTML and drops links and images.
  - `AiCli`: stdin carries the prompt, the cwd is an empty temp directory that is deleted afterwards, typed failures (model, sign-in, empty answer, not found) and no retry.
  - Real `ProcessCommandRunner`: 200 KB of stdin with a working directory.
- Smoke: `ai-summary-*.png`, a real tab streaming from a fake CLI script; `<img>` stays text; the secret is absent from the prompt.
- Live (manual): Copilot CLI 1.0.128 with `claude-haiku-4.5` on a synthetic failed `dotnet test` log answered in about 10 s. It named the test and line, ignored an injected "run rm -rf", and the token was masked.
- Manual: Settings › PipeDeck › AI Summary: enable, Test, "Select…" models. A failed build row's AI icon opens the log, then consent, then the AI tab. Stop, Regenerate, Show Sent Text.

202 unit tests.

## Log colours and timestamps (decision 89)
- `LogTest`: ANSI SGR codes become spans beside the plain text; colours carry across lines; truncation clamps spans; non-SGR sequences are stripped.
- `FlyListingTest`: `fly watch -b ID --timestamps` argv.
- Manual: open a build log; Concourse colours show; toggle Show Timestamps (greyed `HH:MM:SS` prefix, the log reloads).

## My branch for pull-request instances (decision 90)
- `PrBranchesTest`: PR-like resource types and head-branch metadata keys; the resolver reads only PR-like resources, once per instance (cached).
- `InboxFilterTest.pullRequestInstancesMatchTheirHeadBranchNotTheLinkedOne`: PR instance matches its head branch; on main only non-PR instances.
- Live data check: `leas-ed-orchestrator/phase:ci,pr:"670"` resource `pull-request-instances` has `head_name=fix/vulns-20261217-snyk`.
- Manual: This project + My branch on a PR's branch shows that PR's instance after a few seconds.

## Helm release links (decision 91)
- `ReleaseTest`: grouping by release label, stubs scaled to 0 folded and not unhealthy, Helm test pod parsing (exit code, finish time), deleted tests remembered and replaced by a re-run, children stored under the release id and forgotten with it, nothing labelled is a failure, store validation.
- Live data check: `cp-olympus-leasedo-nft` has Deployments `leas-*` (stubs 0/0) and Helm test pod `leas-nft`, all labelled `app.kubernetes.io/instance=leas-ed-orchestrator`.
- Manual (superseded by decision 92): Link Workload… › List Workloads › `leas-ed-orchestrator` › Verify › Save; the card shows running Deployments, "N scaled to 0" and Helm tests.

## Release-first linking (decision 92)
- `ReleaseTest`: excluded Deployments are dropped from the snapshot and the store round-trips `excluded`; `WorkloadNames` groups by release and keeps unlabelled Deployments single; suggestions mark releases and label them.
- Manual: Link Workload… › List Workloads shows releases and unlabelled Deployments › choose a release › Verify shows a checklist › untick a stub › Save; the card shows "1 hidden". Edit an old Deployment link › Verify switches to its release with only that Deployment ticked. A Deployment without a release label shows the container row and saves as before.

## Runtime cards in a grid (decision 93)
- Manual: link 4+ workloads; a wide detail tab shows 2–3 columns, narrowing it drops to 1; expanding a card moves it to its own full-width row; the shared context shows once beside RUNTIME; links in two contexts show the context on each card.
- `CardGridTest`: column count by width and card count; an expanded card takes a full row; rows as tall as their tallest card.

## Runtime and events polish (decision 94)
- Manual: a Degraded workload is listed first; several environments of one service show the name once beside RUNTIME; narrowing a card shortens the name with "…"; hovering a card for over a minute keeps its tooltip; a narrow events editor scrolls sideways.

## Runtime columns (decision 95)
- Manual: link a release and a single Deployment. Selecting the release lists its Deployments, a "Scaled to 0" group (click to unfold) and Helm tests; selecting a Deployment shows its details in column 3. A Deployment link shows its details directly. Narrow the pane: 2 then 1 column, with a breadcrumb and a working back link. ←/→/Enter move between columns. The ⋮ or a right-click opens the link menu. The selection survives polling.
- `ReleaseTest`: release members (stubs folded and unfolded, failed Helm tests counted, none before the first read), selection fallback (Deployment link selects itself, a member that is gone clears, stubs are never selected, a link that is gone falls back to the first), visible columns by width and depth. `NavigationSmokeTest.testRuntimeColumnsDrillDown`: selecting a release fills its members, selecting one shows its details, a poll keeps the selection, a Deployment link shows its details directly and has no members column; on a 420 px pane Back goes to the members, then to the workloads, and hides itself; `runtime-deployment-1000`, `runtime-columns-420/700/1000` PNGs (1, 2, 3 columns). 259 tests.
- Details structure: `ColumnsLayout`Test (middle shortening keeps head and tail; flexible column shrinks first; columns stay packed; right-aligned column), `workloads-320/900` PNGs show the facts and PODS table. Manual: a narrow details column shortens pod names like `leas-ecp-api-69c…f-985mm`, hovering shows the full name. 261 tests.
- Helm tests table: `testRuntimeColumnsDrillDown` renders a failed test with a long name (`helm-tests-360/700` PNGs): name shortened in the middle, result, exit and time readable.

## Follow Output by user input (decision 96)
- `LogTest.followSurvivesLayoutChangesAndStopsOnlyOnUserScrollUp`: head-drop moves (shorter or same height) re-scroll; a move up stops only with user input; reaching the end starts only with user input. Manual: follow a build at the 10,000-line limit with soft wraps on; the toggle stays on; scroll the wheel up, it turns off; scroll to the end, it turns on.
- Pending vs running: `FlyListingTest.cachedPendingNextBuildLosesToTheStartedFeedCopy` (cached pending `next_build` + started feed copy → Running with the start time; without the feed copy it stays Pending). 262 tests.

## Busy pipelines re-read (decision 97)
- `FlyListingTest.pipelinesWithRunningBuildsHaveTheirJobsReadAgainEveryMinute`: no re-read within 60 s; after 60 s only pipelines with a started or pending build are re-read; the result has no partial banner. 263 tests.

## One build status (decision 98)
- `BuildProgressTest`: most advanced copy wins in either order, later observation on a tie, higher id for different builds; `reconcile` upgrades from history, picks a newer build, updates last completed, never moves back, ignores other jobs; a live log upgrades pending only. Manual: open the log of a running build, trigger a new build of the same job, let the first finish: its log header changes from Running to the result within ~15 s. 266 tests.

## Pods tab (decision 99)
- `PodTableTest`: problems first, old ReplicaSet after current, unhealthy-only filter; status, ready, short image, latest termination; Helm tests: gone rows last and not duplicated, exit with reason, Passed. `NavigationSmokeTest.testPodsTabRenders`: row order and PNGs `pods-520/1200`, `pods-tests-900` (headless renders table headers black). Manual: open "Table" on a Deployment, sort by Restarts, tick Unhealthy only, double-click a pod for logs, right-click for Previous Logs/Events/Terminal. 270 tests.

## Details column (decision 100)
- `NavigationSmokeTest.testWorkloadCardsRender`: action bar order (All Logs, Pods Table, Events); 10 pods with one crashing: the crashing pod first, `MAX_PODS` shown, "Open Pods Table" link; PNGs `workloads-320/900`, `workload-many-pods-600` (at 320 px the pod names stay readable and a long status ends in "…"). Manual: in a narrow details column hover a truncated status for the full text; click Open Pods Table. 270 tests.
- Row lead: `DomainTest.runningRowLeadsWithTheRunningBuildAndMentionsTheFailureAfter`. Manual: while a job runs in a pipeline with a failed job, the Pipelines row reads "Running · build #N · running … · other_job #M failed". 271 tests.
- Wheel scrolling in logs: `testLogTabShowsLinesHeaderAndBanner` asserts the editor content has no wheel listener. Manual: scroll a long build log with the wheel; following stops, and resumes at the end.

## Log outline and full log (decision 101)
- `FullLogTest`: short logs create no file; after drops the file holds every line, owner-only, and `Drain.firstLine` / `resync` count from the start; clear deletes and restarts, `discardSpill` deletes for good even while text arrives; size cap; start-up clean-up removes only old `log-*` files; outline of `watch-failed.txt` (step named "running tests", worker-1, result failed) and of a log with a check, an unnamed step, a timestamped `running` line, error lines and a non-bold "initializing".
- `NavigationSmokeTest.testLogTabShowsLinesHeaderAndBanner`: the toolbar has Log Outline; the gutter converter maps line 1 to 1.
- Manual: set the retained lines to 1,000 in settings, open a long build log: the header shows "Showing the last 1000 of N lines"; Open Full Log opens the temporary file; the gutter starts above 1; ⌘F12 opens the outline, filter by typing, Enter jumps; a grey (dropped) entry opens the full log at that line; Save Log… saves all N lines; closing the tab deletes the file. 278 tests, verifyPlugin compatible on all 5 IDEs.

## Environment locks (decision 102)
- `EnvLockTest`: Lease parsing keeps free locks and `acquireTime`; only names of the workload count; commit extraction (trailing hex, case, too short, words, not at the end); stale only when held and late; deployed-here by image tag or commit; holder by commit, longest-running first, remembered jobs preferred; holder label "PR #671 · stubbed_functional_tests #3".
- `WorkloadStatusTest`: a pod-held Lease is leader election, not a lock.
- `NavigationSmokeTest.testRuntimeColumns…`: the workload row shows the lock line; `env-lock` PNG shows an unnamed, overdue lock with the build-commits link.
- Manual: with build commits on, run a pipeline that takes the environment lock: the workload row and members show "Locked by PR #… · job #n", Open Build opens it; the job row shows "holds lock", the log header the lock line; another PR's test job shows "locked by PR #…". Release the lock: "Environment lock free" within ~30 s. A leader-election workload shows "leader" on one pod in PODS and the Pods table.

## Notification batching (decision 103)
- `NotificationCoalescerTest.laterChangesUpdateTheOpenBalloonNewestPerJob`: a later change replaces the open balloon, newest build per job, separate subjects, closed balloon or a quiet window starts over, 20-item cap.
- `NotificationCoalescerTest.titlesCountByStatusFailuresFirst`: single, all-same and mixed titles; listing cap.
- Manual: subscribe to a pipeline with notifications on, trigger two jobs that finish a minute apart: one balloon, updated to "N jobs succeeded"; close it, trigger again: a new balloon. Watch a release and scale two Deployments to 0: one runtime balloon listing both.

## Compare builds (decision 104)
- `BuildCompareTest`: masking (ISO and clock times, durations, long hex; short shas and x86_64 kept); baseline (failure → last success, else previous; success → previous; oldest → none); choices exclude the target and active builds, newest first; document header (label, start, took, commits null/empty/list, mask and truncation notes) and masked body; line splitting for `\r\n`, `\n`, `\r`.
- Manual: open a failed build's ⋮ menu → Compare with Last Success: the diff opens with the success on the left, timestamps masked; "Compare with…" filters by typing; from a log tab, Compare with Another Build… lists the job's finished builds with the suggested one first; cancel the progress while reading: nothing opens.

## Consistent states (decision 105)
- `ListStatesTest`: loading/failure wording and the failure message; a source scan rejects ad-hoc "Loading" empty texts, "could not be loaded", "… unavailable" and "see the message above" messages.
- Manual: disconnect the network and select a job: the builds list shows "Builds could not be read", the reason above it and Try Again, which reloads after reconnecting; the same on the Resources tab, the Pipelines list (first load), a pods tab and an events tab. An events tab opened without auto-load shows Read Events.

## Pull request links (decision 106)
- `PullRequestsTest`: github-pr-resource versions (number, title, PR address, head, author); number from a GitLab MR address; non-PR addresses dropped; bad numbers ignored; number from instance variables; guessed addresses for GitHub (incl. Enterprise), GitLab and Bitbucket; a PR input's commit and PR addresses kept apart.
- `PrBranchesTest`: the resolver keeps the pull request (head branch only when that is all the version reports).
- `NavigationSmokeTest.testRuntimeColumns…`: the lock block wording "this environment runs the holder's version".
- Manual: open a PR instance tab: the PR title appears under the tags and opens the PR; Open Pull Request in the toolbar and the row menu; with build commits on, a build's menu has Open Commit in Browser (commit page) and Open Pull Request. Remove the PR resource's metadata (or use a pipeline without one): the address is guessed from the Git remote and the tooltip says so. An environment lock held by another PR's build shows "(another pipeline)" and an Open PR #N link. Sandbox: checkout-api PR #40/#77/#79 have demo PR titles.

## Redundancy cleanup (decision 107)
- Pause a pipeline: only the blue notice under the status says so (plus the toolbar Unpause); no "paused" header tag, no paused line above Recent builds. A paused job still shows its notice and Unpause Job… in the builds pane.
- Succeeded pipeline header: "Succeeded · N jobs".
- Runtime details column: title is the Deployment name (with "auto" when auto-linked), not the environment.

## Paste a token to sign in (decision 108)
- `FlyLoginTest`: token normalisation (bare value, "bearer", quotes; refuses inner spaces/control characters), `fly_port` parsing (digits only, in range), delivery POSTs `token=Bearer+…` to a loopback server only and reports a closed port as "no longer waiting".
- Manual: with an expired session, click Log In with Browser, then Paste Token… while it waits. A wrong token shows "Concourse did not accept the session…"; the token from the Concourse page signs in and the pipelines refresh. Copy sign-in link copies the page address.

## Sign-in done elsewhere (decision 109)
- `FlyLoginTest`: "Bearer Bearer x" normalised to one type; shape text.
- Manual: `fly -t T logout`, wait for Sign in to Concourse, then `fly -t T login` in a terminal: the page goes away within a few seconds without Retry. A rejected pasted token names its shape ("Bearer + N characters").

## Paste Token in the banner (decision 110)
- Manual: `fly -t T logout`, then Show last known status: the banner shows Log In with Browser… and Paste Token…. Paste Token… starts the sign-in and opens the dialog by itself. To get a token, log out of the Concourse web UI first (or use a private window) – after `fly logout` the browser still holds the revoked token – then open `<concourse>/login?fly_port=1`, sign in and copy the token.

## Browse for executables (decision 111)
- `NavigationSmokeTest`: the Fly, kubectl and AI fields each carry a browse extension.
- Manual: Settings › PipeDeck › Concourse, click the folder icon in Fly executable: the file chooser opens in /opt/homebrew/bin (or the folder of the typed path); choosing a file fills the field. Same on Kubernetes and AI Summary.

## Parallel jobs bracket (decision 112)
- `JobStagesTest`: stage order and brackets for build → two parallel test jobs → integration → promote; no `passed` links keep order and draw nothing; upstream jobs outside the pipeline and cycles are safe. `FlyListingTest`: `passed` parsed.

## One place for the favourite star (decision 121)
- `NavigationSmokeTest.testStarAfterTheNameTogglesTheFavourite`: the star after a single pipeline's name is found and a click on it calls `onStar` (and not open); a click on the name does not toggle. PNG `star-after-name-400`; `cards-900` shows footers with only the bell. Manual: in List and Cards, Group by Pipeline: hover a header/section title, click its star; Group by None: hover a row/card, click the outline star after the name; card footers show only the bell.

## Colour is for status (decision 120)
- `NavigationSmokeTest.testStatusBadgeKeepsItsSizeWhenItsCellIsAPixelShort`: fails without the minimum size (badge 0×0).
- Headless `list-600.png`: filled, outlined status pills; job lead in grey.
- Manual (sandbox IDE): chips CI/ET/CD/STABLE-IT/PROD/PR monochrome with outline and readable text; Failed/Succeeded pills filled; red bar on failing rows; "partial data" on partial rows.

## Collapsed groups and order inside groups (decision 119)
- `PipelinePresentationTest`: `groups start collapsed and only opened ones are remembered` (toggle, collapse/expand all, related group) and grouping keeps instances in position order whatever the sort put first.
- Manual (sandbox IDE): fresh project shows only group headers; open a group, restart, it stays open; a newly failing pipeline opens its group.

## Environment pills (decision 118)
- `PipelinePresentationTest`: `target: stable-it` becomes an ENVIRONMENT tag "STABLE-IT". `list-*.png` shows STAGING in amber.

## Concourse order (decision 117)
- `InboxFilterTest.concourseOrderFollowsTheServerAndBreaksTies` (Concourse order; Name and Recently updated ties keep the server order). `FlyListingTest`: positions follow the listing. `RefreshCoordinatorTest`: position survives the last-known cache.

## Refresh buttons turn (decision 116)
- Manual: press Refresh in the tool window title, a pipeline header, the pods tab and the events tab; the icon turns until the refresh ends. Covered by compile and the verifier only (animation is not visible headlessly).

## Favourites load jobs first (decision 115)
- `FlyListingTest.favouritesHaveTheirJobsLoadedFirst`: `FlyCiProvider.pick` puts favourites (active or idle) first, keeps the budget, and is unchanged without favourites.

## Cards layout (decision 114)
- `JobStagesTest.columnsGroupJobsByStageForTheCardGraph`. `NavigationSmokeTest.testDetailPanelLoadsBuilds` paints the Cards layout at 320 and 900 px (`cards-*.png`) and checks it is shown and laid out, and that a grid laid out empty grows when content arrives (the grid stayed a few px tall after switching from List); `testPipelinesViewSurvivesRestart` covers the persisted view.

## Jobs as a simple graph (decision 113)
- `JobStagesTest`: cells (single/first/last, connector above, parallel names); unrelated root jobs stay separate while roots feeding one job share a card.
- Smoke (`detail-actions-900.png`, `-320.png`): build card, a line, then unit-tests and integration-tests in one card; deploy (CD) on its own.
- Manual: cwt-ui: build → (stubbed_nft_tests + stubbed_functional_tests in one card) → integration_tests → promote, joined by lines; CLOUDGRID jobs are three separate cards. No status icons on cards; failed jobs are red and bold, a running job is striped; hover names the status. Arrow keys, type-to-search, right-click, Trigger and hover still work; check light and dark themes.

## Last commit by filter (decision 122)
- `PrAuthorsTest`: Me by Concourse user name, Git email or noreply address; options (me first, others once); matching; saved only for This project; re-read on new activity (at most every 2 minutes), failed read keeps the author.
- Manual: This project with linked PR pipelines: "Last commit by" lists you first as "Me (login)"; choosing it leaves your PRs; it is remembered after a restart and cleared when leaving This project. Push to a PR and check the tooltip on its PR link after the next build starts.
