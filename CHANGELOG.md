# Changelog

## Unreleased
- Kubernetes namespace discovery (decision 87): on clusters with the Hierarchical Namespace Controller, PipeDeck finds the namespaces next to yours (same parent) and lists their Deployments in the background after pipelines load, cached across restarts (24 h / 12 h; "Rediscover now" in Settings › Kubernetes). Deployments there are suggested too; a Deployment with exactly the pipeline's name in one of your namespaces is linked automatically (tagged "auto", removable for good).
- Fixed: the Recent builds list flickered and jumped while a job had a pending build (Fly's job view lags the history, so every refresh reloaded it), and the "why is it stuck" notice relaid itself out on resize, getting worse each time. History now reloads only when a build is new or changes status, rows update in place without moving the scroll, and the notice uses the shared wrapping text.
- Build commits (opt-in, Settings › Concourse): build rows show the commit each build used (short SHA, author, message), with Copy Commit SHA and Open Commit in Browser; read-only Concourse API requests using your existing `fly login` token for that target only (decision 86).
- Navigate › Concourse Pipeline or Job...: type to jump to any known pipeline or job (decision 85).
- Pipeline details: Resources tab (type, last check with status and log, pinned version) and a "why is this job stuck" notice above the builds (paused pipeline/job, failing or missing input checks, pinned inputs, pending causes) (decision 84).
- Build actions (opt-in) now include Pause/Unpause Pipeline, Pause/Unpause Job, Check Resource Now, Pin Version and Unpin, each confirmed (decision 83).
- Settings text always wraps to the window width; each settings tab scrolls on its own (decision 82).
- Kubernetes context pickers (Settings › Kubernetes and the Link Workload dialog) and the Link Workload namespace picker open the native list with type-to-filter; typing a value in the field still works.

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
