# Changelog

Every user-visible change goes under "Unreleased" as it lands; a release renames that section and copies it into the
`<change-notes>` in `plugin.xml`.

## Unreleased
- Build rows: the "Summarise with AI" button (failed builds only) now comes first, so Rerun, Logs, Copy and Browser stay in the same place on every row.
- Fixed: build row icons no longer shift sideways on hover, and the Browser icon no longer blinks on rows with the AI button (rows with different numbers of buttons reused each other's layout).
- Fixed: after Pause/Unpause Pipeline, the header button and "paused" tag update straight away instead of at the next refresh.
- Fixed: the Pause/Unpause Pipeline button switches as soon as the pipeline's state changes, without clicking in the IDE first.
- Docs: README and install guide describe the current features (build actions, commits, Kubernetes, AI, navigation), safety rules and Marketplace install; the Diagnostics capability text lists pause, check and pin.
- Paused pipelines stand out: a blue "paused" tag and a light blue row background in the pipeline list and jobs list, and a notice under the details header with Unpause… (when build actions are on).
- The Pause Monitoring button turns into a play button (Resume Monitoring) while monitoring is paused.
- Fixed: the Runtime section kept refreshing workloads after monitoring was paused; it now stops too (each card's Refresh still works).
- Dev: GitHub Actions CI (test, build, verify on every push and PR) and a release workflow that publishes to the JetBrains Marketplace when a `vX.Y.Z` tag is pushed (decision 88).

## 1.1.0 (prepared 18 Dec 2026, not yet published)
### New
- **Why is it stuck:** a notice above a job's builds explains a pending or stuck build: paused pipeline or job, an input whose check failed or never ran, pinned inputs, or the possible pending causes, with View check log, Show resource, Check now… and Unpause… links (decision 84).
- **Resources tab** in pipeline details: each resource's type, last check (status, time, log) and pinned version.
- **More build actions** (opt-in, each confirmed): Pause/Unpause Pipeline, Pause/Unpause Job, Check Resource Now, Pin Version and Unpin (decision 83).
- **Navigate › Concourse Pipeline or Job...:** type to jump to any known pipeline or job (decision 85).
- **Build commits** (opt-in, Settings › Concourse): build rows show the commit each build used (short SHA, author, message), with Copy Commit SHA and Open Commit in Browser. Read-only Concourse API requests with your existing `fly login` token for that target only (decision 86).
- **Kubernetes namespace discovery** (decision 87): on clusters with the Hierarchical Namespace Controller (HNC), PipeDeck finds the namespaces next to yours (same parent, several parents supported) and lists their Deployments in the background, cached across restarts (24 h / 12 h). Deployments there are suggested too, and linking one adds its namespace to your list. Settings › Kubernetes shows what was found, with "Rediscover now". Clusters without HNC keep using your list. Nothing runs while Kubernetes is off.
- **Automatic links:** a Deployment with exactly the pipeline's name in one of your namespaces is linked automatically after a read-only check, tagged "auto"; removing it is permanent.

### Improved
- Settings text always wraps to the window width; each settings tab scrolls on its own (decision 82).
- Kubernetes context and namespace pickers open the native list with type-to-filter; typing a value still works.

### Fixed
- The Recent builds list no longer flickers or jumps while a job has a pending build, and the stuck notice no longer degrades on resize.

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
