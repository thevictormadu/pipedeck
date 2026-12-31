# Changelog

Every user-visible change goes under "Unreleased" as it lands; a release renames that section and copies it into the
`<change-notes>` in `plugin.xml`.

## Unreleased

## 1.2.2 (31 Dec 2026)
- **Filter by who made the last commit:** in "This project", the "Last commit by" filter narrows pull-request pipelines to one author, with you at the top as "Me (login)". You are recognised by your Concourse user name or your Git `user.email`. Only linked pipelines are covered.
- The pull request link's tooltip says "Last commit by …" instead of "By …": it names the author of the newest commit, who may not have opened the pull request. It is now read again when the pipeline has new builds, instead of staying the same for up to 6 hours.

## 1.2.1 (23 Dec 2026)
- Pipeline cards now fit their visible labels and use the full graph width, even for a single job.
- In AI Summary settings, Select… loads models from the configured Codex, Copilot, Claude Code or Gemini CLI. Custom commands use manual model entry.

## 1.2.0 (20 Dec 2026)
### New
- **Calmer defaults for the Pipelines list:** pipeline groups start collapsed (headers still show counts, running and failing); open the ones you care about and PipeDeck remembers them. A group opens by itself when one of its pipelines newly fails. Inside a group, instances always keep the Concourse order (ci, et, stable-it, prod, then pull requests) while the groups themselves follow the chosen sort, so rows no longer reshuffle with every build. Defaults otherwise stay List, Recently updated, Group by Pipeline, All.
- **The favourite star is in the same place in List and Cards:** a pipeline group has its star at the right end of its header, and a single pipeline has a clickable star right after its name (filled when a favourite, shown on hover otherwise). Card footers now show only the notification bell.
- **Fewer colours in lists:** colour is kept for status. Instance chips (CI, ET, STABLE-IT, PROD, PR #925) share one monochrome style, with a fill, an outline and full-strength text, so they stay easy to read without competing with status. Status pills keep their coloured fill and gain a matching outline. The failing or running job next to the status is shown in muted text, so the pill carries the emphasis. Failing rows keep their red bar on the left.
- **Concourse order:** View Options › Sort By › Concourse order lists pipelines, and the instances of each pipeline, in the order your team set in Concourse (`fly order-pipelines` / `order-instanced-pipelines`), as on the Concourse dashboard (e.g. ci, et, stable-it, prod, then pull requests). The other sorts use that order for ties, and Name keeps instances of one pipeline in Concourse order instead of alphabetical.
- **Refresh shows progress:** the Refresh buttons (tool window, pipeline header, pods and events tabs) turn while a refresh runs.
- **Cards layout:** View Options › Layout › Cards shows pipelines as a grid of Concourse-style cards: a status bar, the name or instance vars, a mini graph of the jobs (stages as columns, parallel jobs stacked, running jobs striped, paused jobs blue) and a footer with status, time and the notify and favourite buttons. Groups, sorting and filters work as in the list; click a card to open it, right-click for the usual menu, or use the arrow keys, Enter and Space. The choice is remembered with the other view options. A pipeline whose job list has not been read yet says "loading jobs…" (not "no jobs"), and favourites have their job lists read first, so their cards fill in on the first refresh.
- **Runtime in columns:** the RUNTIME section is laid out like a file browser. The first column lists linked workloads (problems first), the second the selected release's Deployments, a folded "Scaled to 0" group and its Helm tests, and the third the selected Deployment's details. A single Deployment link skips the middle column and shows its details next to the list. Rows use icon-only status pills, so the environment and name have room; "Helm release" sits on the namespace line. The details column is laid out as labelled facts (Status, Revision, Image, Namespace, Deploy job) and a PODS table with aligned Ready, Status, Restarts and Age columns; long pod names and images are shortened in the middle so the distinguishing suffix stays visible (full name in the tooltip). Helm tests use the same kind of table (Pod, Result, Exit, Finished, Logs, Events) instead of one long line that was cut off; a version shared by all tests is shown once above it. A narrow pane shows one or two columns with a breadcrumb and a back link (Back now goes back one column, and appears whenever the pane is too narrow for all columns). Use the arrow keys or Enter to move between columns, or type to search. The ⋮ on a workload (or a right-click) opens Edit, Refresh, Watch and Unlink. When every link uses the same Kubernetes context it is shown once next to RUNTIME, and the CI notice is shorter ("Ready, but the latest CI build did not succeed.").
- **Link by Helm release:** the Link Workload dialog has one "Workload" field. List Workloads offers each Helm release in the namespace, plus Deployments that belong to no release (linked on their own). For a release, tick the Deployments to show on the card; unticked ones are hidden (the card says "N hidden"), and Deployments the chart adds later appear automatically. Suggestions and automatic links are made per release too ("Suggested: Helm release X"). Entering a Deployment that belongs to a release switches to that release with only that Deployment ticked, so editing an older Deployment link turns it into a release link; existing Deployment links keep working unchanged until edited.
- **Link a Helm release:** the Link Workload dialog can link a whole Helm release (everything labelled `app.kubernetes.io/instance=NAME`) instead of one Deployment; this is now the default link type (suggestions still prefill a Deployment). The runtime card shows the release's overall health, its running Deployments as usual, Deployments scaled to 0 (e.g. test stubs) folded into one line and not counted as unhealthy, and its Helm test pods with result, exit code, finish time, version, logs and events. A passed test that Helm deleted is still listed as last seen. Several links (Deployments or releases) per namespace were already possible.
- **Pods tab:** a Deployment's pods (or a release's Helm test pods) open in an editor tab as a sortable table: Pod, Status, Ready, Restarts, Age, Node, Image and Last termination (reason, exit code, when); Helm tests show Result, Exit, Started and Finished, with tests Helm already deleted greyed at the end. Problems come first; "Unhealthy only" hides the rest. The toolbar and right-click menu offer Logs, Previous Logs, Pod Events, Shell in Terminal and Copy Pod Names / kubectl command; double-click opens Logs. The tab refreshes every 30 seconds while it is shown. Open it from "Pods Table" under a Deployment's details, "Pods Table" in the Deployment menu, or "Open in table" next to HELM TESTS.
- **Deployment details:** All Logs, Pods Table, Events and Terminal are labelled links under the Deployment's facts instead of unlabelled icons. The PODS list shows at most 6 pods, problems first (the same order as the pods tab), with "N more · Open Pods Table" for the rest. Restarts are shown in the Status column ("CrashLoopBackOff · 14 restarts"), so pod names keep their room in a narrow column; a long status is shortened with "…" (full text on hover).
- **Environment locks:** a Lease named after a linked release or Deployment and held by something other than one of its pods (for example a pipeline holding `app-0.325.0-SNAPSHOT-314422fb` while its tests run) shows as an environment lock: a "Locked by …" line on the workload row and a block above the members (or above a Deployment link's details) with the Lease, holder, whether it is the version deployed here, how long it has been held and when it was last renewed, a warning when renewal is overdue, and "Environment lock free" when nobody holds it. With build commits on, the holder is matched by commit to the running build of the pipeline (e.g. "PR #671 · stubbed_functional_tests #3", with Open Build). Read-only.
- **Lock hints on the CI side:** a running build holding a lock gets a "holds lock" tag on its job row and a line in its log header; a running build of a job seen holding the lock while another build holds it gets "locked by PR #…" and "this build may be waiting for it".
- **Leader pods:** the LEADER section is gone; the pod holding a leader-election Lease is tagged "leader" in the PODS rows and the Pods table (tooltip: Lease and renewal), and a late renewal shows as a warning. Leases are now re-read every 20 seconds (other optional resources stay at 2 minutes).
- **Compare builds:** a finished build's menu has "Compare with Last Success (#N)" (or the previous build) and "Compare with…"; the log tab has "Compare with Another Build…". Both logs open in the IDE diff viewer, older on the left, each headed by its status, start time, duration and commits, with clock times, durations and long hex ids masked so the diff shows what changed rather than when. Read-only.
- **Pull request links:** a pull-request pipeline shows its PR title under the tags in its tab, linked to the PR; "Open Pull Request" is in the tab toolbar, the pipeline row menu and a build's menu, and the PR title is in the row tooltip. Read from the newest version of the pipeline's PR resource (no extra calls: the same read that finds the branch for "My branch"); when the resource gives no address, it is guessed from the `pr` instance variable and the linked Git root's remote and marked as a guess.
- **Locks name the pull request:** an environment lock held by a PR build links to that PR, and says "(another pipeline)" when it is held by a different pipeline from the tab you are in. "The version deployed here" now reads "this environment runs the holder's version".
- **Log outline:** the Log Outline button in a build log (or the File Structure shortcut, ⌘F12 / Ctrl+F12) lists the build's steps (named after their `running …` line, or the resource for checks), the worker each ran on, the first error-looking line of each step with the step's error count, and the result. Type to filter; Enter jumps to the line.
- **Full log on disk:** when a log grows past the line limit (10,000 lines by default), the whole log is kept in a temporary file readable only by you, deleted when the log tab closes (stopped at 1 GB). The header says "Showing the last N of M lines" with Open Full Log and Save Full Log…; Save Log… now saves the whole log. Line numbers count from the start of the build, so they match the full log, and outline entries that are no longer shown open the full log at that line. Short logs never touch the disk. Pod logs get the same full log.
- **Coloured build logs:** build and pod logs keep the colours, bold and other styles the build prints (the same as the Concourse web UI), drawn with your theme's console colours.
- **Show Timestamps** (build log toolbar): prefixes each line with the time Concourse received it, greyed out. Remembered across logs.
- **My branch finds pull-request pipelines:** for instances of linked pipelines (e.g. one instance per PR), PipeDeck reads the head branch from the PR resource's latest version (`head_name`, as in github-pr-resource; `source_branch` for GitLab) once per instance in the background, so checking out a feature branch shows the PR pipeline building it. PR instances no longer count as building the linked branch (e.g. main).
- **Paste a token to sign in:** "Paste Token…" (on the sign-in page and in the expired-session banner; it starts the sign-in if needed) takes the token Concourse shows when the browser cannot hand the session back to Fly (for example, the browser is on another machine or localhost is blocked). It goes only to the waiting `fly login` on this machine, which checks and saves it; PipeDeck keeps no copy. "Copy sign-in link" puts the page address on the clipboard to open it elsewhere. Signing in from a terminal (`fly login`) is picked up within seconds, without clicking Retry.

### Improved
- **Jobs as a simple graph:** each job is a card tinted by its status (striped while running), ordered by stage from each job's `passed` inputs, as in the Concourse graph. Jobs that run in parallel share one card, and a short line joins a stage to the one it follows. The tooltip says "Runs in parallel with … · after …". Unrelated jobs (no `passed` links) are separate cards without lines. The card colour replaces the status icon; failed jobs are bold and the tooltip names the status. Keyboard, Trigger, the menu and type-to-search work as before. Serial groups and max-in-flight are not shown (they are only in the pipeline config, which PipeDeck does not read).
- **Browse for executables:** the Fly, kubectl and AI tool path fields in settings have a browse button that opens the file chooser (Finder on macOS); typing a path or leaving it empty still works. The Concourse settings text now mentions signing in from the tool window.
- **Less repetition in the pipeline tab:** a paused pipeline is stated once, in the notice under the status (with Unpause…), instead of also as a header tag and in the builds pane; a succeeded pipeline reads "Succeeded · 4 jobs" instead of "All 4 jobs succeeded"; the runtime details column names the Deployment only, since the environment is the row selected in the first column.
- **Fewer, updated balloons:** when more builds of a pipeline finish while its balloon is still showing (within 5 minutes), PipeDeck updates that balloon instead of adding another: "web: 1 failed, 2 succeeded" with the builds listed, newest build per job. Runtime alerts of the Deployments in one workload link share a balloon the same way ("checkout: 3 runtime changes in nft"), and builds related to your push share one. Closing a balloon starts a new one next time.
- **Consistent loading and error states:** lists and tables say "Loading builds…" while reading, and "Builds could not be read" with the reason above and a Try Again link when reading fails (builds, resources, pipelines, pods, events), instead of "unavailable" or "see the message above" without a way to retry. Events that are read on request show a Read Events link.
- **One build status everywhere:** the job row, the "why is it stuck" notice and the build log header now agree with the build history. A build log that is streaming live never shows Pending, and a log header no longer stays on Running after the build has finished when a newer build has started meanwhile.
- **Fresher job details while builds run:** for pipelines with a running or pending build, the job list (paused jobs, inputs, next build) is read again at most once a minute instead of only when the pipeline changes.
- **Runtime polish:** problem workloads (Degraded, Progressing, not read yet) are listed first, then Ready, then Scaled down. When every linked workload has the same name, it is shown once next to RUNTIME and the cards show only the environment. Long names are shortened with "…" in narrow cards (full name on hover). The "observed … ago" times update in place, and cards are no longer rebuilt every 15 seconds (once a minute at most, and not while the pointer is over them), so tooltips and hover stay put. The empty RUNTIME section explains what linking gives you.
- **Kubernetes events:** in a narrow editor the table scrolls sideways instead of squashing the Message column; the empty table says when events were not read yet or the latest refresh failed.
- Changed: lines that look like errors are no longer turned red (that hid the build's own colours); they keep their gutter and scrollbar marks.

### Fixed
- **CI:** `verifyPlugin` failed on an override-only API call in the pods popup menu; it now reads the menu's actions without invoking `getChildren`.
- **Open Commit in Browser on pull-request inputs:** "Open Commit in Browser" on a pull-request input opened the pull request; it now opens the commit, and "Open Pull Request" opens the PR.
- **Mouse wheel did not scroll build and pod logs** (since the Follow Output fix); only dragging the scrollbar worked.
- **Running pipeline row named the failed job:** a pipeline with a running build and an earlier failure showed "Running" next to the failed job (e.g. "Running · stubbed_nft_tests #2 · build #3 running"). The row now leads with the running build and adds "stubbed_nft_tests #2 failed" after it, like the pipeline tab's header. A failed pipeline still leads with the failure.
- **Running builds shown as Pending:** a build that had started could still show Pending in the job row ("unknown" time), the build log header and the "why is it stuck" notice, because the cached job list still had the build as queued. The newest known state now wins.
- **Follow Output:** following no longer switches off on its own in long logs (for example at the 10,000-line limit, when older lines are dropped, or with soft wraps). It now stops only when you scroll up yourself (mouse wheel, scrollbar, keys, Find), and turns back on when you scroll to the end.
- **Follow Output switched itself off** when the view changed size (a header row or the find bar appearing, resizing, long lines wrapping, old lines dropped), so the log stopped at an older line. Now only scrolling up stops following, and the Follow button always shows the current state.

## 1.1.0 (18 Dec 2026)
### New
- **Why is it stuck:** a notice above a job's builds explains a pending or stuck build: paused pipeline or job, an input whose check failed or never ran, pinned inputs, or the possible pending causes, with View check log, Show resource, Check now… and Unpause… links (decision 84).
- **Resources tab** in pipeline details: each resource's type, last check (status, time, log) and pinned version.
- **More build actions** (opt-in, each confirmed): Pause/Unpause Pipeline, Pause/Unpause Job, Check Resource Now, Pin Version and Unpin (decision 83).
- **Navigate › Concourse Pipeline or Job...:** type to jump to any known pipeline or job (decision 85).
- **Build commits** (opt-in, Settings › Concourse): build rows show the commit each build used (short SHA, author, message), with Copy Commit SHA and Open Commit in Browser. Read-only Concourse API requests with your existing `fly login` token for that target only (decision 86).
- **Kubernetes namespace discovery** (decision 87): on clusters with the Hierarchical Namespace Controller (HNC), PipeDeck finds the namespaces next to yours (same parent, several parents supported) and lists their Deployments in the background, cached across restarts (24 h / 12 h). Deployments there are suggested too, and linking one adds its namespace to your list. Settings › Kubernetes shows what was found, with "Rediscover now". Clusters without HNC keep using your list. Nothing runs while Kubernetes is off.
- **Automatic links:** a Deployment with exactly the pipeline's name in one of your namespaces is linked automatically after a read-only check, tagged "auto"; removing it is permanent.
- **Paused pipelines stand out:** a blue "paused" tag and a light blue row background in the pipeline and jobs lists, and a notice under the details header with Unpause… (when build actions are on).

### Improved
- Settings text always wraps to the window width; each settings tab scrolls on its own (decision 82).
- Kubernetes context and namespace pickers open the native list with type-to-filter; typing a value still works.
- Build rows: "Summarise with AI" (failed builds only) comes first, so Rerun, Logs, Copy and Browser stay in the same place on every row.
- The Pause Monitoring button turns into a play button (Resume Monitoring) while monitoring is paused.
- README and install guide describe the current features, safety rules and Marketplace install.

### Fixed
- The Recent builds list no longer flickers or jumps while a job has a pending build, and the stuck notice no longer degrades on resize.
- Build row icons no longer shift sideways on hover, and the Browser icon no longer blinks on rows with the AI button.
- After Pause/Unpause Pipeline, the header button and "paused" tag update straight away, without waiting for a refresh or clicking in the IDE.
- The Runtime section no longer refreshes workloads while monitoring is paused (each card's Refresh still works).

### Development
- GitHub Actions CI (test, build, verify on every push and PR) and a release workflow that publishes to the JetBrains Marketplace when a `vX.Y.Z` tag is pushed (decision 88).

## 1.0.1
- Marketplace compatibility fix for 2025.1–2025.2: the reworked Terminal API (2025.3+) is now called through reflection, so the plugin no longer references `com.intellij.terminal.frontend.*` packages that older IDEs lack (decision 81). No functional changes.

## 1.0.0 (first public release, JetBrains Marketplace)
Published as "PipeDeck for Concourse CI" (MIT).
- Pipelines tab only (inbox = "Recently updated" order), status/favourites/team filters, closable detail tabs.
- Job and build history, followed-pipeline notifications, live and historical build logs in editor tabs with source links.
- Optional build actions with confirmation: Trigger New Build, Rerun with Same Inputs, Abort (decision 74).
- Optional read-only Kubernetes view: Deployments (collapsible), pods, logs of all pods, events, HTTPRoutes, ConfigMaps and Secrets; kubectl terminal shortcuts (decisions 73–75).
- Optional "Summarise with AI" using your own AI CLI on a masked excerpt (decision 76).
- Settings in tabs; Demo data source removed; Concourse-first name and logo (decisions 77–79).
- Works in any IntelliJ-based IDE 2025.1 or later (decision 80).

## 0.1.0-beta.1 (internal beta, not published)
Job/build monitor beta for Concourse via the Fly CLI.
- Pipelines tab with status, favourites, team and instance-variable filters, search, grouping, "recently updated" inbox order and unread state.
- Pipeline detail tabs: jobs, build history, exact build selection, newer-build banner, browser links.
- Build logs in read-only editor tabs: live streaming and historical replay, search, follow, save; closing a tab stops only the local watcher.
- Native notifications for subscribed jobs (failures only by default), coalesced, no notifications for old builds.
- Multiple teams per target; last-known cache with stale/partial/auth-expired states and copyable `fly` hints.
- Read-only safety: only `targets`, `userinfo`, `pipelines`, `jobs`, `builds`, `watch`, `--version` may run (enforced in code).
- Settings → Diagnostics: safe capability report (names left out unless chosen).
- Not included: structured per-step status and per-step logs for Fly builds (decision 47).

## 0.1.0-SNAPSHOT
- Phase 0/1A: build setup, domain model, fake provider, Home/Detail UI, log editor tab, settings, tests.
