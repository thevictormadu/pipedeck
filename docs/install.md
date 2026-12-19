# PipeDeck for Concourse CI: install and use

PipeDeck watches Concourse pipelines, jobs and builds inside JetBrains IDEs. It runs your installed `fly` CLI with your
existing login. Optional features (build actions, build commits, Kubernetes, AI summaries) are off until you turn them on.

## 1. Requirements
| | Supported |
|---|---|
| IDE | Any IntelliJ-based IDE 2025.1 or later (build 251+), e.g. Rider, IntelliJ IDEA, WebStorm, PyCharm, GoLand. Verified on Rider 2026.2.2 (main manual testing); the verifier passes on 2025.1, 2025.2, 2025.3, 2026.2 and 2026.3, and it loads on IntelliJ IDEA Community 2025.1. |
| OS | macOS (Apple silicon) tested. Windows/Linux untested. |
| Fly CLI | 8.3.x tested (against Concourse 8.3.4). Must already be logged in: `fly -t <target> login`. |
| Network | Whatever `fly` can reach. PipeDeck opens its own connection only for Build Commits (read-only GET requests to your target's server). |
| Optional | `kubectl` (Kubernetes runtime), an AI command-line tool (Summarise with AI), Git (related builds). |

## 2. Install
- **Marketplace:** Settings → Plugins → Marketplace, search "PipeDeck for Concourse CI", Install.
- **From ZIP:** build it with `./gradlew buildPlugin` (output `build/distributions/pipedeck-<version>.zip`), then
  Settings → Plugins → ⚙ → Install Plugin from Disk… and choose the ZIP (do not unzip it).

Restart if asked. The **PipeDeck** tool window appears on the right stripe. Uninstall: Settings → Plugins → PipeDeck → Uninstall.

## 3. Configure
**Settings → Tools → PipeDeck** (tabs: Concourse, Monitoring, Kubernetes, AI Summary, Diagnostics)
- **Fly executable:** auto-detected from `PATH`, `/opt/homebrew/bin`, `/usr/local/bin`, `~/bin`; or set a path.
- **Target:** pick a saved `fly` target. **Teams:** comma-separated, or **Choose…** from the teams you belong to (empty = the target's own team). **Test Connection** checks login and every team.
- **Build Actions** (Concourse tab): allow trigger/rerun/abort, pause/unpause and check/pin/unpin, each confirmed.
- **Build Commits** (Concourse tab): show the commit each build used, read from the Concourse API with your `fly login` token.
- **Monitoring:** enable/pause, refresh interval (default 30 s, with jitter), notifications (failures / all changes of subscribed pipelines / off), log options, compact list.
- **Kubernetes:** context and namespaces for the read-only runtime view; namespace discovery status and Rediscover now.
- **AI Summary:** the AI command-line tool and model to use.
- **Diagnostics:** clear activity history; **Copy Capability Report** for support.

Settings are stored per machine in `pipedeck.xml` (not synced). Favourites, subscriptions and read state are per project
(workspace file). A last-known snapshot cache lives in the IDE system directory under `pipedeck/`.

## 4. Use
- **Pipelines tab:** filter by status, favourites, team (when several are loaded), group and instance variables; search; sort by *Recently updated* to use it as an inbox (unread rows are marked), or by *Concourse order* (the order your team set in Concourse). Paused pipelines have a blue tag and background.
- Open a pipeline for a **detail tab**: jobs and resources, build history (with commits if turned on), why a job is stuck, and the RUNTIME section for linked Kubernetes workloads. **Favourite** a pipeline (star); **subscribe** (bell) for notifications.
- **View Logs** opens the exact build log in an editor tab: live while running, replayed when finished. Closing the tab stops only PipeDeck's local `fly watch`, never the build.
- **Navigate › Concourse Pipeline or Job…** jumps to any pipeline or job by typing.
- **Monitoring** keeps running while the tool window is closed (at most once a minute when something can notify, otherwise every 5 minutes); the stop button in the tool window title pauses it.

## 5. Known limitations
- **No structured steps for Fly builds.** Step status, step durations and per-step logs need the Concourse events API, which Fly exposes only via `fly curl`, and that puts the login token on the `curl` command line (visible to other local users). PipeDeck doesn't use it (decision 47). Detail tabs say so and offer the full build log.
- Pin and unpin work only in the target's own team (Fly has no `--team` for them); other teams use the browser.
- Kubernetes namespace discovery needs HNC on the cluster; without it, PipeDeck uses the namespaces you list.
- Fly prints a version-mismatch warning when CLI and server versions differ; PipeDeck tolerates it, but use a matching `fly` where possible.
- Expired logins show a full-page **Sign in to Concourse** state. **Log In with Browser** runs `fly -t <target> login -b` only when you click it (Fly opens your browser and saves the session; PipeDeck never sees your password). If the page shows a token instead of signing you in (browser on another machine, localhost blocked), **Paste Token…** hands it to the waiting Fly on this machine; Fly checks and saves it, PipeDeck keeps no copy. Or copy the command and run it yourself, then Retry.
- Very large logs keep only the most recent lines up to the retained-line limit (Settings; default 10,000). **Save** writes the displayed lines; raise the limit, or use `fly watch` in a terminal, for the complete log.

## 6. Privacy and security
- Fly: read commands only (`targets`, `userinfo`, `pipelines`, `jobs`, `builds`, `watch`, `resources`, `resource-versions`, `--version`), enforced in code; no `fly curl`. With Build Actions on, also `trigger-job`, `rerun-build`, `abort-build`, `pause-`/`unpause-pipeline`, `pause-`/`unpause-job`, `check-resource`, `pin-`/`unpin-resource`, each after confirmation. `fly login -b` runs only when you click Log In with Browser.
- Kubernetes: read-only `kubectl` (get, logs, events; Secrets only by name on your click), checked against an allowlist (`docs/kubernetes-capability.md`).
- The `~/.flyrc` token is read only with Build Commits on, for read-only GET requests to that target's server; never stored, logged or put on a command line.
- Summarise with AI sends a masked log excerpt to the AI tool you configure, and shows the exact text before the first request in each project (`docs/ai-capability.md`).
- Error messages are sanitised (host only; tokens and credentials in URLs removed). The capability report leaves out target, team names and custom paths unless you choose to include them. No telemetry.
- Pipeline names, statuses and log text stay on your machine (the last-known cache stores metadata only, not logs).

## 7. Support
Raise issues with the PipeDeck owner. Include:
1. **Settings → Tools → PipeDeck → Copy Capability Report** (choose *Leave Out* unless names are needed).
2. What you did, what you expected, a screenshot (check it for internal names first).
3. If the IDE reported an error: **Help → Show Log in Finder**, and the PipeDeck-related lines from `idea.log` (check them for internal names first).
