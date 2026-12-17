# Changelog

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
