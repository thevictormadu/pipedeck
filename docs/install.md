# PipeDeck 0.1.0-beta.1: install and use (internal beta)

PipeDeck is a **read-only job/build monitor** for Concourse inside JetBrains IDEs. It runs your installed `fly` CLI with
your existing login. It is not published to JetBrains Marketplace; share the ZIP only within the team.

## 1. Requirements
| | Supported in this beta |
|---|---|
| IDE | Any IntelliJ-based IDE 2025.1 or later (build 251+), e.g. Rider, IntelliJ IDEA, WebStorm, PyCharm, GoLand. Verified on Rider 2026.2.2 (main manual testing); the verifier passes on 2025.1, 2025.2, 2025.3, 2026.2 and 2026.3, and it loads on IntelliJ IDEA Community 2025.1. |
| OS | macOS (Apple silicon) tested. Windows/Linux untested. |
| Fly CLI | 8.3.x tested (against Concourse 8.3.4). Must already be logged in: `fly -t <target> login`. |
| Network | Whatever `fly` can reach; PipeDeck itself opens no connections. |

## 2. Install from ZIP
1. Get `pipedeck-0.1.0-beta.1.zip` (build it with `./gradlew buildPlugin`; output in `build/distributions/`). Check its SHA-256 matches the one published with the build.
2. In the IDE: **Settings → Plugins → ⚙ → Install Plugin from Disk…**, choose the ZIP (do not unzip it).
3. Restart if asked. The **PipeDeck** tool window appears on the right stripe.

Update: install the newer ZIP the same way. Uninstall: Settings → Plugins → PipeDeck → Uninstall.

## 3. Configure
**Settings → Tools → PipeDeck** (tabs: Concourse, Monitoring, Kubernetes, AI Summary, Diagnostics)
- **Fly executable:** auto-detected from `PATH`, `/opt/homebrew/bin`, `/usr/local/bin`, `~/bin`; or set a path.
- **Target:** pick a saved `fly` target. **Teams:** comma-separated, or **Choose…** from the teams you belong to (empty = the target's own team). **Test Connection** checks login and every team.
- **Monitoring:** refresh interval (default 30 s, with jitter), notifications (failures only / all subscribed / off), log retention limits.
- **Diagnostics:** clear activity history; **Copy Capability Report** for support.

Settings are stored per machine in `pipedeck.xml` (not synced). Favourites, subscriptions and read state are per project
(workspace file). A last-known snapshot cache lives in the IDE system directory under `pipedeck/`.

## 4. Use
- **Pipelines tab:** filter by status, favourites, team (when several are loaded), group and instance variables (Target, etc.); search; sort by *Recently updated* to use it as an inbox (unread rows are marked).
- Open a pipeline for a **detail tab**: jobs, build history, build status/timing, browser link. **Favourite** a pipeline (star); **subscribe** to individual jobs (bell) for notifications.
- **View Logs** opens the exact build log in an editor tab: live while running, replayed when finished. Closing the tab stops only PipeDeck's local `fly watch`, never the build.

## 5. Known limitations
- **No structured steps for Fly builds.** Step status, step durations and per-step logs need the Concourse events API, which Fly exposes only via `fly curl`, and that puts the login token on the `curl` command line (visible to other local users). PipeDeck doesn't use it (decision 47). Detail tabs say so and offer the full build log.
- Read-only by design: no trigger, abort, pause or retry.
- No Git ("My branch") correlation beyond manual pipeline links; no Kubernetes integration (later phases).
- Fly prints a version-mismatch warning when CLI and server versions differ; PipeDeck tolerates it, but use a matching `fly` where possible.
- Expired logins show a full-page **Sign in to Concourse** state. **Log In with Browser** runs `fly -t <target> login -b` only when you click it (Fly opens your browser and saves the session; PipeDeck never sees your password or token). Or copy the command and run it yourself, then Retry.
- Very large logs keep only the most recent lines up to the retained-line limit (Settings; default 10,000). **Save** writes the displayed lines; raise the limit, or use `fly watch` in a terminal, for the complete log.

## 6. Privacy and security
- Runs only `fly targets`, `userinfo`, `pipelines`, `jobs`, `builds`, `watch` and `--version`, enforced in code. No commands that change targets or pipelines; no `fly curl`. The only exception is `fly -t <target> login -b`, run solely when you click Log In with Browser.
- Never reads `~/.flyrc` tokens, never stores credentials, sends nothing anywhere, and has no telemetry.
- Error messages are sanitised (host only; tokens and credentials in URLs removed). The capability report leaves out target, team names and custom paths unless you choose to include them.
- Pipeline names, statuses and log text stay on your machine (the last-known cache stores metadata only, not logs).

## 7. Support
Raise issues with the PipeDeck owner. Include:
1. **Settings → Tools → PipeDeck → Copy Capability Report** (choose *Leave Out* unless names are needed).
2. What you did, what you expected, a screenshot (check it for internal names first).
3. If the IDE reported an error: **Help → Show Log in Finder**, and the PipeDeck-related lines from `idea.log` (check them for internal names first).
