# Decisions

1. **Build against the local Rider** (`local("/Applications/Rider.app")`, override with `-Ppipedeck.ideDir=`). No download needed; guarantees the API matches the target IDE.
2. **`sinceBuild=262`, no `untilBuild`**; JDK 25 toolchain to match the IDE runtime.
3. **Platform-only plugin** (`com.intellij.modules.platform`) so it is not tied to Rider and can later be tested on IDEA.
4. **Package/ID `dev.pipedeck` is a placeholder** pending owner confirmation.
5. **Single Gradle module**; layers by package: `domain`, `application`, `infrastructure`, `ui`.
6. **Navigation**: pipeline details = closable tabs inside the tool window (tab ✕ via `canCloseContents="true"`) (deduplicated by stable pipeline id); logs = read-only tabs in the main editor (deduplicated per stream). Home tab is non-closable.
7. **Log viewer** is a platform viewer editor with a bounded buffer (10k lines / 5 MiB / 8192 chars per line). ANSI/OSC/control characters are **stripped, not coloured**; clickable stack-trace links are deferred.
8. **Stop stream** only stops local observation (tooltip says so). Saving a log needs a sensitivity confirmation.
9. **Demo only**: no network, no CLI, no credentials. A clearly labelled "Simulate Activity" action and settings checkbox drive fake transitions; demo subscriptions are seeded once.
10. **Persistence**: favourites/subscriptions in workspace file; app settings in non-roaming `pipedeck.xml`. Inbox is in memory in 1A.
11. **Identity**: server-id wins, otherwise name + canonical instance vars (lossless, `1` ≠ `"1"`); a local target alias is never part of identity.
12. **Deferred**: repeated-failure grouping, "My Project"/environment filters (need Git/K8s mapping), multi-select status filters in the UI (model supports sets).
13. **Platform smoke test** runs only when an IDEA install is supplied; Rider excluded (see testing.md).
14. Repository: `git init` inside `pipedeck/` (its parent folder holds only the spec).
15. **Single list instead of Inbox + Pipelines + Favourites tabs.** Sorted by "Recently updated" the Pipelines list is the inbox; unread (from the inbox reducer) is shown per pipeline and opening a pipeline marks it read. Scope chip: All / Favourites / Subscribed / Unread. The tool window "PipeDeck" id label is hidden (client property `HideIdLabel`).
16. Filter chips are custom (`FilterChip`): dimmed "Label ▾" when unset; value with ✕ when set.
17. **Pipeline row design.** Title line: name (middle-ellipsis), unread dot, instance-variable tags (dropped first when narrow), quiet relative time, star (shown only when pinned, hovered or selected). Detail line: status pill (icon + text), lead text (failing build + failed step, or longest-running build with elapsed time and "+N more"), and one mark per job whose *shape* carries status (dot/cross/ring/square/dash). Failed rows get a 3px left accent strip in addition to the pill. Running times repaint every 5s while visible.
18. **Compact mode** (Settings › Appearance): one line per pipeline with an icon-only pill.
19. **Group chip** (None / Status / Team) adds non-selectable header rows; status groups are Needs attention, Running, Healthy, Other. Grouping is not reset by "Reset filters". Missing favourites go under "Unavailable".
20. **Detail view layout.** Header: name + tags, toolbar (Pin, Subscribe, Refresh, Copy name), "team · refreshed HH:MM" (stale warning), status pill + one-line summary. Body: compact grouped job list (auto-selects failed > running > first; auto-fitted to its rows in narrow mode unless the user moves the divider) and a build pane (title + build picker, status pill + started/took/age, newer-build banner, View Logs / Jump to failed step / copy build ID, capability note). *Superseded by decision 72.*
21. **Steps are a flat, indented list** (`StepList`) rather than a tree: DefaultTreeUI cannot paint full-width rows, which the failure accent, timeline bar and right-aligned durations need. Chevrons/Left/Right collapse; Enter/double-click open logs. The timeline bar is hidden below 420px.
22. **Offscreen snapshot checks.** The IDEA smoke test paints the detail and list panels at 320/900px and can save PNGs (`-Ppipedeck.snapshotDir=`). Icons do not render headless and the theme is light, so this checks layout only.
23. **Group by Pipeline is the default.** Instances of the same pipeline (provider, server, team, name) collapse under one header with "N · k running" and a red "k failing" alert. Headers toggle with click/Enter/Left/Right; a collapsed group auto-expands when a member newly needs attention. A single instance without vars stays a plain row. Collapse state is in memory only.
24. **Semantic instance chips.** phase/stage → upper-case (indigo), pr → "PR #n" (teal), prod-like env → upper-case (failure tint); other vars → "k: v". Text always carries the meaning; in the detail view chips sit on the line below the title.
25. **Facet chips derived from instance vars** (max 3, ordered by frequency). PR-like keys and keys with >6 values offer Has/No; others list values. A facet that disappears drops its selection.
26. **Recent-builds column at ≥900px** replaces the build dropdown (hover shows a logs icon). Skipped from the reference UI: pause/trigger/run (read-only plugin), Kubernetes/Helm menus, exclude-by-pattern toggles (hide failures), List/Tree toggle.
27. **Detail tab titles use the short chips** ("checkout-api · CI · PR #40"), capped at 32 characters by shortening the name, never the chips; the tooltip keeps team / full name.
28. **Group hierarchy cue.** Members are indented 28px and joined by a vertical guide under the header chevron; their failure strip is drawn on the guide (the list edge belongs to top-level rows); separators between members are inset, and only the last member has a full-width separator, closing the group.
29. **Log tab redesign.** One compact header (status pill, pipeline link › build, chips, meta line; breadcrumb in the tooltip) with the toolbar on the right; a failure banner naming the failed step and error-line count with First/Next links; error lines get a gutter bar and scrollbar marks; line numbers and the console font. Search uses the platform find bar (⌘F) instead of a custom field, accepting the platform's regex handling over our time-limited one (`LogSearch.find` remains for tests and future use).
30. **Log writes run inside an undo-transparent command**, required by Rider 2026.2 (the tab was empty before); a new viewer starts from the whole retained buffer (`LogBuffer.resync`).
31. **Quiet list header.** Two rows only: search plus a View Options icon (Sort By / Group By, set-once settings), then one row of filter chips with a right-aligned count ("9 of 14 · 3 unread", details in the tooltip) and a DEMO chip. Scope and Status always show; other filters show while they fit and otherwise move under "More", but a filter with a value is never hidden. The healthy-state banner row is gone: last refresh time is in the Refresh tooltip, and "Mark Shown Pipelines as Read" is in the ⋮ menu.
32. **Project and branch focus.** "This project" is a scope option (All · Favourites · This project · Subscribed · Unread), not another chip, and becomes the default once the project has links. Links are manual and user-approved (row/group menu "Link to This Project", or ⋮ "Link Pipelines to This Project…"), stored per project in the workspace file, and cover all instances of a pipeline. "My branch" appears only under This project, offers the current branch of each Git root, follows checkouts with one root, and matches a branch instance variable, else the branch given when linking; a pipeline whose branch is unknown never matches. "My commit" (exact revision evidence) is later. Git is read through the bundled Git plugin as an optional dependency; without it, My branch is hidden.
33. **Bell on the row, not the star.** Subscribing changes behaviour (notifications), so it is the one-click row action: an outlined bell on hover/selection, a filled blue bell when subscribed (shape and colour), Space toggles it. Favourites stay in the row menu, the detail toolbar and the scope chip. Favourite and subscription are independent; the "subscribe when pinning" setting was removed. The detail toolbar uses the same bells, bell first, and says "Add to/Remove from Favourites".
34. **Phase 1B data choices.** One Fly target at a time; team chosen in settings (default: the target's team). Refresh = `fly pipelines --json` + `fly builds --current-team --json` (first load `--since` 7 days, then incremental) every 30s while visible, slower when hidden, with backoff on errors; jobs and history are fetched when a detail tab opens. Pipelines without recent builds say "No recent activity", never a guessed status. Last-known status is cached across restarts (no logs, no secrets). Finished builds' logs come from `fly watch`. PipeDeck never runs `login` or `sync` and never reads tokens; auth expiry shows a copyable `fly -t X login`. Commands run through one runner (argv only, no shell, closed stdin, timeouts, tree kill). Demo data stays behind a Data source setting.
35. **Targets and auth.** Targets are read from `fly targets --print-table-headers` (parsed by header offsets; unknown layouts are rejected as an incompatible CLI), never from `~/.flyrc`, so tokens are never read. Fly's printed expiry short-circuits a known-expired session without a network call; "n/a" means unknown, not valid. Auth, team-membership and missing-target failures stop automatic retries and show the exact command to run (`fly -t X login`, `fly targets`) with Copy, plus Open settings and Retry. The settings page only runs a network call when the user presses Test Connection.
36. **Fly listing model.** A pipeline's status comes from the newest build per job: `fly jobs -p` when fetched (complete snapshot), else jobs seen in the team builds feed (incomplete, says so). `fly jobs` runs for recently active pipelines only, newest first, max 24 per refresh, and again only when `last_updated` changes or a new build appears for an unknown job; opening a pipeline always fetches it. Resource-check builds (no job) are ignored. Instance refs JSON-quote every value (Fly parses them as YAML, so `pr:272` would be a number and not match `"272"`). Auth/target/CLI failures fail the whole refresh; enrichment and partial-parse problems are warnings, never an empty success. Archived pipelines are not listed. The connection preflight is cached for 10 minutes and redone after any failure.
37. **Polling and last-known status.** Polling follows `RefreshPolicy`: the configured interval while the tool window is visible; while hidden, at most every 60s if subscribed pipelines can notify (so failures are not missed), else every 5 minutes; backoff doubles from that interval up to 5 minutes. The last successful snapshots are cached on disk per data source, target and team (snapshot metadata only; never logs, tokens or commands) and restored after a restart as clearly marked last-known data: it is stale until the first refresh succeeds, does not count as an observation for unread/notifications (the first fresh refresh is the baseline), and does not report missing favourites. Demo data is never cached.
38. **Fly logs = `fly watch -b ID`.** It replays the whole log and follows a running build until it ends, so one command serves both modes. The exit code is ignored (failed builds exit 201); build status always comes from the API. Version warnings on stderr are not errors. Closing the tab or Stop kills only the local `fly watch` process; PipeDeck never aborts, hijacks or intercepts builds. No step structure from Fly (Phase 1D spike).
39. **Favourite the pipeline, subscribe to the instance** (refines 33). A favourite covers every instance of a pipeline (stored as `provider|server|team|name`, like project links), so Favourites keeps showing new PR/branch instances; a subscription stays per instance, because notifications should follow a specific branch or PR. In Group by Pipeline, the group header has a star (outlined on hover, filled when favourite; click or Space toggles; header menu Add/Remove Pipeline from Favourites); instance rows keep the bell. Ungrouped rows show a small star after the name and use the row menu. Favourites saved per instance are migrated to their pipeline on the first refresh that finds them; unresolved ones stay listed as Unavailable.
40. **No team filter** (superseded by 45). PipeDeck shows one team per target (chosen in settings), so a team filter would always have one value; switching team is a setting. The "Unknown" status option is relabelled "No status / no recent activity" because that is what it matches.
41. **Browser links only from the verified route.** Concourse 8 prints `/teams/T/pipelines/P/jobs/J/builds/N?vars.K=<url-encoded JSON>` in its own build logs; PipeDeck builds pipeline, job and build links from that route and the canonical server identity, and hides the action (no guessed link) in demo mode, for non-http servers, for variable names containing characters Concourse would read as a nested path, and for values that may be flattened nested objects. Actions: list row menu, detail toolbar, job menu, build line (globe icon), log toolbar.
42. **Notifications coalesce per pipeline.** One refresh produces at most one balloon per subscribed pipeline (failures first, listing each job when several changed) and a single summary balloon when more than 3 pipelines changed at once. Failures-only stays the default; restored last-known data and the first refresh never notify (baseline).
43. **Log reconnects replay and de-duplicate.** `fly watch` can only start from the beginning, so a lost stream is retried automatically (2 s, 5 s, 15 s; the budget resets whenever new output arrives) and the already-shown prefix is skipped after a checksum confirms the replay matches; if it differs, the log reloads once from scratch with a note rather than splicing. Login/target/CLI problems are never retried. When a live stream ends, the pipeline is re-fetched so the build status comes from the API, not the log's last line. Reconnect (manual) always reloads from the start.
44. **Status colours follow Concourse.** Running (started) is amber, pending (queued, not started) is grey, succeeded green, failed/errored red. In the row job marks, success and failure are both filled dots (owner request; status is still named in row text, badges and tooltips), running is an amber ring and pending a grey ring. Unread accents keep the IDE focus blue.
45. **Several teams per target.** The Teams setting takes a comma-separated list (empty = the target's own team; "Choose…" lists the teams from read-only `fly userinfo`). Every team is verified before any request. A refresh runs `fly pipelines --json [--team T]` per team and one `fly builds -n A -n B --json` for all of them; `jobs`, `builds -j` and `watch` pass `--team` from the pipeline's own team. One team failing (e.g. membership removed) is a warning and keeps that team's last known pipelines; a session problem (expired login, missing target/CLI) fails the refresh. When more than one team is loaded the list shows a Team filter, the team on group headers and ungrouped rows, and Group by Team. The last-known cache scope includes the team list.
46. **Running is an amber clock, pending a grey dashed ring.** A static spinner looks stuck, and animating list rows costs constant repaints. Instance-variable filters list up to 100 values with type-to-search ("has / no" only beyond that), so Target shows its real values. View Options moved to the filter bar, next to the count.

## 47. No `fly curl`; release as a job/build monitor beta (PD-040 outcome)
The plan and events API would give exact per-step status and logs, but `fly curl` puts the bearer token in curl's process arguments. The owner chose not to use it. PD-041/042 (structured step adapter, per-step log filter) are deferred. Fly builds keep "Fly does not report structured steps" and the full build log via `fly watch`. The release is labelled a job/build monitor beta as the spec gate requires. The fixtures from the spike stay in `src/test/resources/fly/8.3/` for a future adapter that does not expose the token (for example, a native HTTP client reading `~/.flyrc`, which would need its own decision).

## 48. Read-only command allowlist enforced in code; internal beta packaging (PD-044/045)
- `FlyCli` refuses any subcommand outside `targets`, `userinfo`, `pipelines`, `builds`, `jobs`, `watch` (and `--version`) before a process starts. `curl` is excluded because of decision 47. Tested.
- Internal API usage removed so the verifier passes: the Git plugin check is done by class visibility, `ActionToolbar.setMinimumButtonSize`, and the banner action is added once.
- Settings → Diagnostics → Copy Capability Report: versions and features; target, team names and custom paths only if the user opts in. Nothing is sent anywhere.
- Version `0.1.0-beta.1`. Install docs are in `docs/install.md`. Not published to Marketplace.

## 49. Commit correlation is candidate-only (Phase 2, owner decision 17 Dec 2026)
`fly builds --json` has no input versions; build-to-version links are only available from the API (`/builds/ID/resources`), which needs `fly curl` (decision 47) or reading the token (decision 35). The owner chose neither. Consequences:
- The only **exact** commit fact is "Concourse has detected commit X on resource R", from read-only `fly resource-versions -r P/R --json` (to be added to the allowlist with `resources`).
- Builds of linked jobs after detection are shown as **possibly related** (timing + branch), never "your commit built/failed".
- "My Commit" filter and "Your changes built" notifications (spec §7) are therefore not offered; "My Branch" and "My Project" remain. Revisit if an approved exact source appears.

## 50. Pipeline bindings: Git resource and Git root, suggested only when unambiguous (PD-051)
- A linked pipeline (all instances, by group key) stores the branch it builds, the Concourse Git resource that fetches this project's code and, in multi-root projects, the Git root (`ProjectSettings` `linkedPipelines` / `linkedResources` / `linkedRoots`). Unlinking clears all three.
- Git resources come from read-only `fly resources -p P --json` (type `git` only) plus the newest `fly resource-versions -r P/R -c 1 --json`, whose metadata `url` (commit web URL) gives the repository. Fly does not return the resource's `source.uri`. Both commands were added to the allowlist.
- The link dialog prefills a resource only when exactly one resource's repository is a remote of a project root (forks/mirrors never match) or the pipeline has a single Git resource with no repository reported; the root only when one root matches. Prefills are marked "suggested" and saved only with Save. Remotes are shown normalised (host/path), never raw URLs.

## 51. Find this project's pipelines automatically; link only on confirmation (owner choice)
- After the first successful refresh, PipeDeck shortlists pipelines whose name matches a project repository's name or one of its top-level sub-project folders (folders with a build file in them or one level down; monorepos often have one pipeline per sub-project) — same name, team prefix, or containment of at least 6 characters; at most 20; no Fly calls — and verifies each with read-only `resources`/`resource-versions` (≤3 at a time). A pipeline is only reported when one of its Git resources fetches the same repository (normalised host/path; forks and mirrors don't count).
- "Search all pipelines…" checks every other pipeline in the background (2 at a time, progress, Cancel, results so far kept; already-checked pipelines are skipped).
- Results appear as a banner in "This project" (and in any view while nothing is linked): **Link** saves the bindings (resource, root, branch) and switches to This project; **Review…** opens Link Pipelines with them prefilled as suggestions; **Search for more…** runs the full scan when some were already found; **Dismiss** is remembered per pipeline. Several pipelines can be linked to one project. Nothing is linked without a click.

## 52. Following a push: exact detection, candidate builds, bounded waiting (PD-052/053)
- **Push** = the upstream branch moved to a HEAD that was already local (from Git4Idea repository-change events, so IDE and CLI pushes both count once the IDE sees the refs). A pull/fetch that moves HEAD is never treated as the user's push.
- **Targets** = linked pipelines with a Git resource, bound to the pushed root (or unbound in a single-root project); PR instances and instances whose branch variable is another branch are skipped; at most 4 instances per pipeline, 12 overall. Linked pipelines without a resource are named in the banner with "Link pipelines…".
- **Waiting** polls read-only `fly resource-versions -c 10` every 20 s for up to 10 min (paused with monitoring), with Cancel; a newer push of the same root replaces the older one. If the newest version is on another branch, the target is "not followed". Timing out says explicitly that this is not a build failure.
- **Confidence** (`BuildMatcher`): EXACT only when a provider reports the build's input revision (Fly does not); CANDIDATE when a build started between the poll before detection and the poll before a newer version appeared; otherwise nothing. If Concourse already had the commit at the first check, the window start is unknown and no build is a candidate. The banner says "possibly related" and never "your commit built/failed".

## 53. Related to your push group; no "My Commit" filter (PD-054)
- "This project" shows a collapsible **Related to your push** group at the top while a followed push has builds in its detection window: at most one build per job (latest if related, else last completed), exact before candidate, newest first. Rows say "possibly related" (or "built <sha>" only for EXACT) with a tooltip explaining why; opening a row opens that build.
- No separate "My Commit" filter: Fly never gives exact evidence (decision 49), so it would always be empty. "This project" (confirmed bindings) is the My Project filter and is the default when links exist; "My branch" stays separate.
- **Narrow subscription**: after each tracker poll, only the followed pipelines whose Git resource has detected the commit are refreshed (at most 12, only while the track is active, at most 10 min), instead of polling everything faster.
- Always reachable linking: a "+" Link Pipelines… button in This project and "Find Pipelines That Build This Project" (re-scan, restores dismissed suggestions) in the ⋮ menu.

## 54. Push notifications with confidence; source locations in logs (PD-055)
- When a build in the "Related to your push" group finishes, one balloon per build (at most 3 per refresh): "Possibly related to your push · <pipeline>: <job #n> <status>" with the reason (Fly does not report which commit a build used). "Your changes built" / "Build with your changes failed" only for EXACT evidence, which Fly never gives. Any outcome is notified, even in "failures only" mode, because following a push is an explicit request; mode Off silences them. A subscribed pipeline does not get a second, generic balloon for the same build.
- Source locations in build logs become links only when exactly one existing local file matches: .NET `in <path>:line N`, Python `File "<path>", line N`, `<path>:N[:C]`, MSBuild `<path>(N,C)`. Build paths (often container paths) are mapped by the longest path suffix (at least folder + file) that exists under a Git root, content root or the project folder; the same suffix in two roots, `..`, bare file names and URLs are never linked. Click, or Jump to Source (F4) at the caret, opens the file at that line. Setting "Link source locations in build logs to project files" (on by default). Bounded: 2,000 links and 300 distinct paths per log, lines over 2,000 characters skipped. Explicit container path mappings are left for later.
- Public APIs only (range highlighters + editor mouse listeners), not the internal `EditorHyperlinkSupport`.

## 55. Phase 2 validation outcomes (PD-056)
- **Consecutive pushes**: a newer push of the same root no longer drops an older push that Concourse already detected. The older track stays (its window closes when the newer version is detected), so its candidate builds stay related and are still notified. An older push still waiting is replaced, because Concourse may never see it as a separate version. Related builds are attributed per build, not per pipeline, and rows name their commit when the group holds more than one.
- **Multi-root**: a linked pipeline without a Git root is never followed in a multi-root project; the push banner names it ("choose the Git resource and Git root … in Link pipelines") instead of guessing a root.
- **Phase 2 gate** (spec): correct matching when evidence exists (EXACT only with a reported revision; Fly gives none); no "your changes" wording without exact evidence; unknown correlation is explicit (banner states, timeout wording, "possibly related"); This project is the default scope when links exist; All stays available. Validated by `Phase2ScenarioTest`; owner check with a real push is still open.


## 56. Kubernetes access: read-only kubectl, explicit scope, shown in pipeline details (PD-060, owner choices)
- **Off by default** (Settings › PipeDeck › Kubernetes (read-only)). kubectl is found like Fly (explicit path wins, else PATH and common folders). The child PATH adds kubectl's folder and common install folders so kubeconfig sign-in plugins (kubelogin, aws) work when the IDE was started from the Dock.
- **Explicit scope**: every cluster command passes `--context` and `--namespace` (and `--request-timeout`); the kubeconfig's current context is never used, switched or edited. Namespaces are typed by the user, never listed (listing is commonly forbidden, as in the approved cluster).
- **Allowlist** (`KubeReadOnly`, checked before a process starts): `version`, `config get-contexts -o name`, `get -o json` of Deployments, ReplicaSets, Pods, Events, HTTPRoutes and Leases, and `logs` (container, tail, previous, follow). No Secrets/ConfigMaps, `exec`, `port-forward`, YAML, all-namespaces, watch or writes. No `auth can-i`: access is learned from the reads themselves (Check Access).
- **Scope extended (owner)**: HTTPRoutes (Gateway API; how traffic reaches the workload) and Leases (leader election held by the workload's pods) are read in the bound namespace when the cluster has them and the user may read them; otherwise "not available"/"not allowed", never an error. Deployments, ReplicaSets and Pods are required; the rest are optional.
- **Placement (owner)**: Kubernetes appears only inside the pipeline detail tab (a Runtime section for the pipeline's linked workloads), plus pod logs and events in the main editor. No separate Workloads tab or Home view (the spec's Workloads Home view is replaced).
- Spike results: docs/kubernetes-capability.md. Approved for read-only use: `sky-cks-cti-dev-eu-west-1-eks` / `cp-olympus-leasedo-stable-it` (dev). Tests use synthetic data only (owner choice; no local cluster).

## 57. Pipeline → workload links (PD-061)
- A link is **pipeline (all instances) + optional deploy job → environment label → context, namespace, Deployment**, plus an optional default container. Several links per pipeline (dev/staging/prod, several services); the same pipeline cannot link the same workload twice. Stored per project in the workspace file (personal, never shared); invalid hand-edited entries are ignored.
- Created only in **Link Workload…** (RUNTIME section of the pipeline detail tab, shown when Kubernetes is enabled). Saving requires **Verify**: a read-only preview of exactly that Deployment (`get deployment NAME`), its ready count, revision and containers, plus reads of ReplicaSets and Pods (required) and Events (optional). Changing context, namespace or name invalidates the preview. "List Deployments" lists names in the typed namespace on request only.
- The Deployment **UID** is recorded at verification; the same name with another UID is shown as recreated (edit shows it; PD-062 will show it in the status). A Deployment without a pod selector is refused (its pods could not be identified by ownership).
- The environment label is the user's; production is never inferred from names. Removing a link changes nothing in the cluster. Each link offers a copyable read-only `kubectl … get deployment` command.

## 58. Sign in from the expired-session page (owner request)
- When the Fly session has expired, the Pipelines tab shows a full-page **Sign in to Concourse** state instead of the list (the stale list stays one click away: "Show last known status", which keeps a compact banner with the same sign-in link).
- **Log In with Browser** runs `fly -t TARGET login -b` — the only exception to the read-only allowlist, separate from it (`FlyLogin`) and started **only by that click**, never automatically or on a timer. Fly opens the target's own sign-in page and saves the session itself; PipeDeck passes no credentials, reads no token, uses no `-c`/`-n`/`-u`/`-p`/`-k` flags (the saved target's URL and team are reused), keeps stdin at /dev/null (no token prompt), shows only the sign-in URL from Fly's output ("Open sign-in page again") and classifies failures without echoing stderr.
- Bounded to 5 minutes, cancellable (Cancel kills the local process); success triggers an immediate refresh. "Copy command" and Retry remain for users who prefer a terminal.
- Spec line "no automatic login" still holds: this is a user action, equivalent to the user running the command, and does not change any other target or setting.
- Stream runner fix found while testing: cancelling a stream now kills the process at once (a blocked read previously kept it alive until it exited on its own); also applies to `fly watch`.

## 59. Live workload status in pipeline details (PD-062/063)
- **Reads** (all `get … -o json`, explicit context/namespace): the linked Deployment by name; ReplicaSets and Pods narrowed with `--selector=` built from `matchLabels` (whole namespace when the selector has expressions). HTTPRoutes → Services (only if routes exist) → Leases are optional: cached 2 minutes per context/namespace, a type the cluster does not have is not asked again, other failures are shown muted. No watches; at most one refresh every 30 s per link, **only while its pipeline tab is showing** (plus the Refresh button).
- **Ownership, not names**: a pod belongs to the Deployment only if its controller is a ReplicaSet owned by the Deployment UID *and* its labels match the selector. The current ReplicaSet is the one whose revision annotation equals the Deployment's; other pods are marked "old revision". Without ReplicaSets, pods are not guessed.
- **Health** (pill): Degraded (ProgressDeadlineExceeded, a current-revision pod in CrashLoopBackOff/ImagePull/OOMKilled/…, Available=False, or fewer ready than desired with no rollout in progress), Progressing (generation not yet observed, rollout updating, or scaling), Scaled down (0 desired), Ready (all desired updated, ready and available), else Unknown. Problems on old-revision pods do not degrade health. Unreadable Pods are shown as such, never as zero pods (health then comes from the Deployment status alone).
- **CI vs runtime stay separate**: the card only calls out the contrast (CI succeeded but degraded; CI failed but ready). A ready workload says "Observed ready; not verified to be running a particular build" — readiness is never presented as proof of a build without digest/revision evidence.
- **Placement**: one card per link in the RUNTIME section of the pipeline tab (pill, environment, Deployment, observed time, summary, notices, collapsible pods with tooltips for containers/images/digests/last termination, image + digest, routes, leases). No Workloads Home view (owner choice, spec allows inline). Pod logs and events come next (PD-064/065) in the main editor.
- A recreated Deployment (UID differs from the verified link) is flagged on the card.

## 60. Pod logs and events in the main editor (PD-064/065)
- **Entry points**: click a pod row in a RUNTIME card → Logs / Previous Logs per container (the link's default container first), Pod Events, Copy Pod Name. "Events" next to the Pods toggle and "Deployment Events" in ⋮ open Deployment-scope events. Each opens a main-editor tab; no tool-window log view.
- **Log identity**: one tab per exact (context, namespace, pod name, pod UID, container, current/previous); reopening focuses the tab and starts no second process. The header always shows pod › container, current or previous instance, context/namespace, environment and Deployment.
- **Command**: `kubectl --context C --namespace N logs POD -c CONTAINER --tail=1000 [--follow | --previous] [--timestamps]`; a follow stream has no request timeout; previous logs are read once (20 s). Timestamps is a display toggle that reloads the tail. Log streams share the live-log limit with build logs (Settings, default 3).
- **No automatic retry or pod switching**: a retry re-reads only the tail and could silently show another container instance. Exit 0 is shown as "Ended" (follow) or "Previous" (complete); errors are classified (no previous container, pod gone, sign-in, forbidden). When the stream is not live and the pod's UID is no longer in the Deployment's latest observation, the tab says so and offers "Open logs of <current pod>" — an explicit click, never automatic. Stop kills only the local process; Reconnect reloads the same pod and container.
- **Events**: `get events -o json` in the link's namespace, matched by **involved object UID only** (Deployment + owned ReplicaSets + owned pods, or one pod) — never by name prefix, so a recreated pod with the same name or another workload's events are excluded. Table (last seen, type, reason, object, count, message), newest first, sortable; Warnings only and reason filters; refreshed every 15 s while the tab is showing (no watch; `-w` stays disallowed) and on Refresh. A failed refresh keeps the last list marked stale; unreadable ReplicaSets/Pods make the result explicitly partial. The tab states that the cluster keeps events only for a limited time (~1 h).
- Log content is never logged or included in tests' output; the live test prints only line counts.

## 61. Workload link suggestions from configured namespaces (owner request, before PD-066)
- **Why not read the namespace from Concourse**: the deploy job only carries `CKS_CLUSTER_NAME`, `P2P_CTI_DEPLOYMENT_TYPE`, `RUNWAY_ENVIRONMENT` and a run dir; the namespace is computed inside the repo's p2p `Taskfile.yaml` (`tenant-contextAlias-deploymentType`). Guessing that formula would be fragile, so PipeDeck lists Deployments only in namespaces **the user configures**.
- **Settings**: Kubernetes › Namespaces is a pill input: type one namespace, press Enter (or comma/Tab) to add it; invalid names (not a DNS label) stay in the field with an inline reason and are never saved. Check Access checks each namespace and stops on a cluster-level failure. Saving a link adds its namespace to the list.
- **Matching** (no fuzzy names): exact Deployment name = pipeline name (100), Deployment `pipeline-…` (60), pipeline `deployment-…` (50); names compared lowercase with `_` → `-`. When the instance has an environment var (`target`, `env`, `environment`, `stage`, `deployment_type`, `deploy_target`), the namespace must equal it or end with `-value` (+30) — so `stable-it` never matches `…-stable-it-nft`. Up to 3 suggestions per pipeline.
- **Reads**: one `get deployments -o json` per configured namespace, only while a pipeline tab with no hidden RUNTIME is showing, cached 5 minutes; failures (e.g. forbidden) are shown per namespace, never retried in a loop.
- **Still explicit**: a suggestion only prefills the Link dialog (environment = matched value, deploy job = the single `deploy` job) and runs Verify; Save remains the user's action. "Not this one" dismisses a suggestion per pipeline group (project-local).

## 62. Usability fixes from the first real link (owner feedback)
- **Save stayed disabled after Verify** when Save/Enter had been pressed while Verify was still running (DialogWrapper keeps the error state); the dialog now clears the error and re-enables Save as soon as everything is valid.
- **Pod rows look clickable**: a "Logs ▾" link per pod plus a hover highlight; the whole row still opens the menu.
- **Format JSON** (pod logs toolbar): detected when ≥ 1/3 of non-blank lines are strict JSON objects/arrays (an optional short prefix such as a kubectl timestamp is kept). Display only: lines that are not JSON are shown as received, error marks and the line cap still apply, and toggling re-renders the retained lines. Disabled when no JSON was detected. Formatted JSON is coloured with the editor scheme's key/string/number/keyword colours (range highlighters on the JSON part only, capped at 60 000, removed on re-render or when old lines are dropped).
- Fixed a ClassCastException when clicking the card's ⋮/refresh icon buttons (the platform passes the mouse event as the source).
- Links are stored in the project's `.idea/workspace.xml` (per machine, not shared through VCS); a test confirms they survive save/reload.

## 63. RUNTIME below the pipeline (owner request)
- The RUNTIME section moved from under the pipeline header to a bottom pane under jobs/builds/steps (vertical splitter, position remembered as `PipeDeck.detail.runtime`, own scrolling, wraps to the pane width). With Kubernetes off the pane is hidden and the jobs use the full height.
- Owner decision: workload links stay **per pipeline group** (all instances), with multiple Deployments allowed; no migration.

## 64. Save project settings right after user changes
- Workload links, dismissed suggestions, favourites, subscriptions and repository links were only written when the IDE saved the project (clean exit or periodic save). A forced quit or a stopped sandbox lost them, so links had to be redone after a restart.
- Each of these user changes now asks the IDE to save the project soon (`SaveAndSyncHandler.scheduleProjectSave`). It is skipped in unit-test mode, and the storage is still the per-machine `workspace.xml`.

## 65. Namespace picker in the link dialog (owner request)
- Namespace is an editable dropdown of the namespaces configured in Settings (plus the suggested or current one). Typing another namespace still works, and Save adds it to Settings as before.
- An "Add in Settings…" link opens PipeDeck settings over the dialog. When it closes, the list reloads, and if the field was empty the first newly added namespace is selected. PipeDeck still never lists namespaces from the cluster.

## 66. Pipelines view survives restarts (owner choice)
- Sort, grouping and filter chips (scope, status, team, branch, updated range, instance variables) are saved per project in `workspace.xml`. Search text is not saved.
- Stale values are dropped: a team or instance-variable value that is no longer loaded is cleared rather than kept hidden. A restored branch stays visible, so it can be cleared, while VCS is still loading.
- A saved view takes precedence over the "This project" default.
- An INFO log line on load records how many workload links and favourites were restored; this confirmed links survive restarts with decision 64.

## 67. Wider link suggestions and dividers (owner request)
- Supersedes the matching rule in decision 61. A Deployment is suggested when its name starts with the first 7 characters of the pipeline name (underscores count as dashes). Every configured namespace is searched, and the instance's environment variable no longer excludes namespaces.
- Ranking order: same name (100), pipeline name plus `-suffix` (60), the reverse (50), other prefix matches (20). A namespace matching the instance environment adds 30.
- The top 5 are shown, followed by a "Show N more" / "Show fewer" link. Suggestions still only prefill the dialog; Verify and Save stay manual.
- A thin divider separates workload cards in RUNTIME.

## 68. Workload health notifications (PD-066)
- Notifications are opt-in per link, using the bell on the RUNTIME card or the ⋮ menu item "Notify on Health Changes". Watched link IDs are stored separately from the link itself, so toggling does not invalidate the live status. Removing a link also stops watching it.
- A watched link is read every 60 s in the background only while all of these hold: Kubernetes is on, monitoring is not paused, notifications are not Off. Background reads are "light": the Deployment, its ReplicaSets and pods (3 gets). They share the 30 s cache with the open tab, so they never duplicate its reads. Routes, services and leases are not read in the background. No `watch`.
- The first observation is a baseline. A problem that already exists when watching starts is not announced.
- Degraded must be seen on 2 consecutive reads, so a one-off blip is ignored. Each episode is reported once (warning). The message names the first failing current pod, its reason and restarts, and a Progressing=False reason.
- "No longer exists" (NotFound) is reported once as a warning. "Cannot be read" (Forbidden/Auth/missing context) is reported once as information. Timeouts and an unreachable cluster are ignored.
- "Ready again" after a reported problem is sent in Failures and All modes. All mode also adds: rollout complete (ready after progressing), scaled down, and Deployment recreated (UID change, which also ends a not-found episode).
- Every ready message says "Not verified to be running a particular build", because CI gives no digest or revision evidence.
- Balloon actions: Show runtime (opens the pipeline tab) and Events. Cluster text is escaped.

## 69. Phase 3 synthetic scenarios (PD-067)
- `WorkloadScenarioTest` steps a scripted fake kubectl through time. Each poll goes through the real monitor fetch, the status model and the alert rules.
- Scenarios covered: rolling update, 2/3 ready, ImagePullBackOff, CrashLoopBackOff, a sidecar not ready (multiple containers), forbidden pods, forbidden Deployment, transient timeouts, a deleted pod replaced, a deleted Deployment, a recreated Deployment, notifications off, and light reads staying within the allowlist.
- Logs with no previous container remain covered in `KubectlTest`.

## 70. Phase 3 safety audit and cluster load (PD-068)
- A whole-session audit test complements the per-command allowlist test. Every feature's actual argv is checked against the allowlist, explicit scope, timeouts and a list of forbidden flags.
- Polling budget per link, asserted on a virtual clock:
  - 7.5 reads/min with the detail tab open;
  - 3 reads/min in the background with the bell on, with the cache shared with the tab;
  - 16 reads/min with an Events tab open, only while it is visible.
- Measured reads take about 1 s each, mostly kubectl start-up and sign-in. The largest response is ReplicaSets at 147 KB, because Deployments keep revision history.
- Accepted as is for a single developer's dev namespace. Neither the events refresh nor the ReplicaSet size is reduced for now; to revisit if feedback shows load concerns.
- The Settings text now lists Services among the read resources.
- Packaging and publishing wait for the owner's approval. `buildPlugin` already produces the zip.

## 71. TRAFFIC, LEADER and CONFIG on RUNTIME cards; ConfigMap values (owner request)
- Each RUNTIME card has three sections, each with an explicit state for: none found, not allowed, not on this cluster, or not read yet.
  - TRAFFIC: HTTPRoutes whose backends are this Deployment's Services. Shows:
    - Accepted/ResolvedRefs status from the route's parent Gateways (the reason and message when False);
    - hostnames as links that open in the browser with the first path (wildcard hosts are not links);
    - path matches, backend Services and Gateways.
  - LEADER: Leases held by this Deployment's pods. Shows the holder pod, when it last renewed, and the lease duration, with a warning when renewal is overdue.
  - CONFIG: ConfigMaps referenced by the pod template (env `configMapKeyRef`, `envFrom`, `configMap` and projected volumes, including init containers), with how each is used and whether it is optional. Taken from the Deployment already read, so no extra reads.
- **ConfigMaps (owner chose full values).** This supersedes the ConfigMap exclusion in decision 56.
  - `get configmaps NAME -o json` is allowlisted by name only. Listing ConfigMaps, or using a selector, is refused (`KubeResource.byNameOnly`), and Check Access does not list them.
  - A read happens only when the user clicks a ConfigMap. The result opens in a read-only YAML editor tab:
    - a header gives where and when it was read, the resourceVersion, how the Deployment uses it, and a note that values may be sensitive;
    - multi-line values use block scalars with exact chomping; single-line values are JSON-quoted;
    - binaryData shows only key and size.
  - Values are not cached, stored or logged. Reopening reads the ConfigMap again and replaces the tab.
  - Secrets remain refused (superseded by decision 74: app Secrets by name).
72. **Pipeline detail is two columns; build actions live on each build row** (owner).
  - Layout: Jobs | RECENT BUILDS at every width (stacked below 520px). The build-detail pane, build picker, newer-build banner and STEPS UI are removed: Fly reports no steps, so the pane only repeated the selected row. `StepList` is deleted; `CiProvider.steps` stays for a future provider.
  - Each build row carries inline actions (`RowContent.actions`): View Logs, Copy Build ID, Open in Browser (only when a web URL exists). They sit right-aligned on the row's second line under the age, with hover highlight and tooltips; the row's context menu offers the same, and Space opens logs.
  - Logs use a notes-style icon (`AllIcons.FileTypes.Text`) everywhere, including pod logs.
  - The label stays "Recent builds": Concourse and Fly call them builds.
73. **RUNTIME cards collapse; logs of all pods of a Deployment** (owner).
  - Cards start collapsed in every new detail tab (session only, not persisted). Collapsed shows the header, summary line and warnings; the chevron or title toggles.
  - "Logs of All Pods" (notes icon on the card header, ⋮ menu) opens one tab: `logs --selector=SEL -c MAIN --tail=300 --follow --prefix --max-log-requests=clamp(pods,5,20)`. MAIN is the linked container or the first app container.
  - Refused for selectors with matchExpressions, before the Deployment is read, or with no pods. `--previous` is never combined with a selector.
  - Pods are those present when the stream started; Reconnect reads the current pods again. Lines keep the `[pod/NAME/CONTAINER]` prefix; JSON formatting skips it.
74. **Build actions (trigger, rerun, abort) and read-only app Secrets** (owner).
  - Build actions are an owner decision under spec §594. They are off by default; Settings › PipeDeck › Build Actions enables them, and the Fly provider must report `buildCommands`.
    - Job rows get Trigger New Build (hidden or disabled when the job has `disable_manual_trigger`).
    - Build rows get Abort while active, otherwise Rerun with Same Inputs. The context menus offer the same.
    - Every action asks first: a dialog names the target, team, pipeline, job and build (abort uses a warning icon). A double click cannot run it twice. The result is a balloon, then that pipeline refreshes.
  - Only exact shapes run, through a separate `FlyWrite` allowlist (the read path's `ReadOnly` still refuses them):
    - `-t T trigger-job -j P/J [--team X]`
    - `-t T rerun-build -j P/J -b N`
    - `-t T abort-build -j P/J -b N [--team X]`
    - Never `--watch` or `--force`. Writes have a 60 s timeout and are never retried.
  - Fly's `rerun-build` has no `--team`, so reruns in a team other than the target's own are refused with a hint to use the browser.
  - The demo provider simulates the actions locally.
  - Not verified against the live Concourse: only the allowlist, argv and demo behaviour are tested.
- **Lease delete dropped.** It was implemented on request, then removed by the owner as too complex. PipeDeck still never changes the cluster.
- **App Secrets, read-only, like ConfigMaps.** This supersedes the Secret exclusion in decisions 56 and 71.
  - CONFIG lists the Secrets referenced by the pod template, with a lock icon: `secretRef`, `secretKeyRef`, `secret` volumes and projected `secret`. imagePullSecrets are excluded.
  - Clicking one runs `get secrets NAME -o json`, by name only; listing Secrets or using a selector stays refused.
  - The values open decoded in a read-only `NAME.secret.yaml` tab with the type and a sensitivity warning. Values that are not UTF-8 text show only their size.
  - Nothing is cached, stored or logged. Background polling and notifications never read Secrets (asserted in `KubeSafetyAuditTest`).
75. **Terminal from RUNTIME cards and pods** (owner).
  - A terminal icon on the card header (and "Open in Terminal" in the ⋮ menu) opens a new IDE Terminal tab, "kubectl · NAME", with `kubectl --context C -n N get deployment NAME -o wide` typed in.
  - A terminal icon on each pod row (and "Shell in Terminal" per container in the pod menu) types `kubectl --context C -n N exec -it POD -c CONTAINER -- sh`. The icon uses the linked container, else the first app container.
  - Commands are typed, never run: the user presses Enter (owner choice). PipeDeck itself still runs no `exec` or writes; `KubeReadOnly` is unchanged.
  - Every command names its context and namespace, so the kubeconfig current context does not matter. A custom kubectl path from Settings is used. Values outside a safe character set are POSIX single-quoted.
  - Uses the Reworked Terminal API (`TerminalToolWindowTabsManager`, `TerminalView.sendText`; experimental, available since 2025.3), through an optional dependency on the bundled Terminal plugin. Without that plugin the icons and menu entries are hidden.
  - The text is sent once shell integration is ready, or after 5 s for shells without it.
76. **Summarise with AI** (owner). Off by default; see `docs/ai-capability.md`.
  - The user's own AI CLI. Presets: GitHub Copilot CLI (verified live), Claude Code, Gemini CLI and Codex CLI (flags from their docs, not verified here), plus Custom (an argument template with `{model}`).
  - Model: a text field plus a "Select…" list of suggestions. Empty means the CLI's default model, and no model flag is passed. Settings also has a Test button (a one-line prompt, no log) and "Ask Again Before Sending".
  - Entry points:
    - an AI icon on failed/errored build rows, plus "Summarise Failure with AI" in the build menu (opens the log, waits for it to load, then summarises);
    - "Summarise with AI" in the toolbars of build log, pod log and events tabs.
    - All are hidden while the feature is off.
  - What is sent:
    - the whole loaded log is masked first (`LogRedactor`: auth headers, secret-like key=value, URL userinfo, AWS/GitHub/Slack/OpenAI tokens, JWTs, PEM blocks, long mixed-case blobs);
    - then an excerpt is cut (`LogExcerpt`: ±20 lines around error lines plus the last 300, omission markers, about 60 KB at most, keeping the tail);
    - the excerpt is wrapped in a fixed prompt that marks the log as untrusted, says there are no tools, and strips forged section markers.
  - How it runs:
    - the prompt goes on stdin, never in argv;
    - once, in a new empty temp directory that is deleted afterwards;
    - Copilot runs with `-s --no-custom-instructions --no-ask-user --available-tools= --disable-builtin-mcps --sync-session=off --no-auto-update`;
    - 2-minute limit, Stop kills the process tree, no retry, its own runner (it never takes a log-stream slot).
  - Consent: the first request in each project shows the exact masked text, its size, the CLI and the model. Presets whose tools cannot be switched off (Gemini, Codex, Custom) ask every time.
  - The answer streams into a read-only "AI: …" editor tab with Stop, Regenerate, Copy Summary and Show Sent Text. It is rendered by `AiMarkdown`, which escapes all HTML and renders no links or images, so nothing can be fetched. Code blocks are wrapping monospaced blocks rather than `<pre>` (Swing never wraps `<pre>`), so long lines such as registry URLs wrap instead of scrolling sideways.
  - PipeDeck stores neither the excerpt nor the answer. The Capability Report shows only the preset and whether a model is set.
77. **Settings in tabs** (owner). Settings › Tools › PipeDeck has five tabs: Concourse (connection, build actions), Monitoring (refresh, notifications, logs, appearance), Kubernetes, AI Summary, Diagnostics. Each tab is its own form; the page applies, resets and validates all of them (an invalid field selects its tab). The last tab shown is remembered for the IDE session.
78. **Demo data source removed** (owner). Settings no longer offer "Demo (synthetic data)"; PipeDeck always reads Concourse through Fly. The DEMO tag, Simulate Activity, demo scenarios and demo subscription seeding are gone, and any stored demo choice is ignored. The synthetic provider (`FakeCiProvider`, `DemoScenario`) now lives in test sources only; UI smoke tests inject it with `PipeDeckService.useProviderForTests`.
79. **Concourse-first name and logo** (owner). Marketplace name "PipeDeck for Concourse CI" (descriptive "for X" use; the description says PipeDeck is not affiliated with Concourse), and the description leads with Concourse and `fly`. Only Concourse is supported today; the `CiProvider` port keeps other CI systems possible. Logo: a rotor of three white cards around a green status hub with motion swooshes, a nod to Concourse's propeller without copying it. Gradient tile for the plugin icon (`META-INF/pluginIcon*.svg`), a monochrome glyph for the tool window (`icons/pipedeck*.svg`). Tool window, settings and internal ids stay "PipeDeck".
80. **IDE 2025.1+** (owner). `sinceBuild=251`, no `untilBuild`: every IntelliJ-based IDE from 2025.1 (Rider, IDEA, WebStorm, PyCharm, GoLand…).
  - Bytecode Java 21 (2025.1 runs on JBR 21) and Kotlin `apiVersion` 2.1, the stdlib bundled with 2025.1; built with JDK 25 and Kotlin 2.4.
  - `jvmDefault = NO_COMPATIBILITY`: no compiled stubs that call platform interface default methods (some were `@Internal` in 2025.1–2025.2, and `EditorTabTitleProvider.getEditorTabTooltipHtml` only exists from 2026.1, so it is overridden explicitly).
  - Own AI icon (`icons/aiSummary*.svg`); `AllIcons.Actions.AiIntentionBulb` only exists from 2026.1.
  - Terminal (decision 75): the reworked tab API is used when its class is visible (2025.3+); otherwise the classic `TerminalToolWindowManager.createShellWidget`, with the command written to the TTY without a newline (typed, not run). The Terminal plugin is detected through PipeDeck's own class loader (no internal `PluginManagerCore.loadedPlugins`). The reworked API is called through reflection (decision 81).
  - `verifyPlugin` checks IC 2025.1, IC 2025.2, IU 2025.3, RD 2026.2 and IU 2026.3; `./gradlew runIde251` starts IntelliJ IDEA Community 2025.1 with the plugin.
81. **No bytecode references to the reworked Terminal API** (Marketplace). The JetBrains Marketplace verifier reported "Package not found" (critical) for `com.intellij.terminal.frontend.toolwindow`/`.view` on 2025.1–2025.2 and ignores local `verifier-ignored-problems.txt`. `TerminalTabs` now looks those classes up by name and calls them through reflection; reflective failures are caught and logged like linkage errors. The local ignore entry is removed. Released as 1.0.1.
