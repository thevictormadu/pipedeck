# PipeDeck for Concourse CI

![PipeDeck logo](docs/images/logo-sheet.png)

Concourse CI in your JetBrains IDE. PipeDeck watches your Concourse pipelines, jobs and builds next to your code, using
the `fly` CLI and the login you already have. Works in any IntelliJ-based IDE 2025.1 or later (Rider, IntelliJ IDEA,
WebStorm, PyCharm, GoLand, …).

## Features
- **Pipelines** across the teams you choose: status, favourites, filters (status, team, group, instance variables) and
  search. Sort by *Recently updated* to use the list as an inbox, or by *Concourse order* to see pipelines as ordered on the Concourse dashboard; paused pipelines are tagged and tinted blue.
- **Pipeline details:** jobs and build history, resources with their last check and pinned version, and *why is it
  stuck* (paused pipeline or job, failing or never-run input check, waiting for inputs).
- **Notifications** for the pipelines you subscribe to (failures only, all changes, or off).
- **Build logs** in editor tabs: live while running, with search, error navigation and links to your source files.
- **Build actions** (optional, each confirmed): trigger, rerun or abort builds; pause or unpause pipelines and jobs;
  check, pin or unpin resource versions.
- **Build commits** (optional): the commit each build used (SHA, author, message), with Copy SHA and Open Commit in Browser.
- **Navigate › Concourse Pipeline or Job…:** jump to any pipeline or job by typing.
- **Kubernetes runtime** (optional, read-only `kubectl`): Deployments, pods, logs, events, ConfigMaps and Secrets for
  the services a pipeline deploys, browsed in columns (workload › Deployment › details). Workloads are suggested and linked by Helm release (choose which of its
  Deployments to show; stubs scaled to 0 are folded away; Helm test pods included), or as a single Deployment when it
  belongs to no release. Namespaces next to yours are found through HNC when the cluster has it.
- **Summarise with AI** (optional) for failed builds, pod logs and events, using your own AI command-line tool
  (Copilot CLI, Claude Code, Gemini CLI, Codex CLI or custom) on a masked log excerpt.

## Safety
- Never logs in on your behalf (except `fly login -b` when you click *Log In with Browser*, optionally finished with a token you paste), never syncs Fly and never
  edits pipeline configuration.
- Everything that changes Concourse is off until you turn on *Build Actions*, and each action asks first.
- Fly and `kubectl` commands are checked against allowlists before any process starts. Kubernetes access is read-only.
- The `~/.flyrc` token is read only if you turn on *Build Commits*, and then only for read-only GET requests to that
  target's server; it is never stored, logged or put on a command line.
- No telemetry.

## Links
- **What changed:** [`CHANGELOG.md`](CHANGELOG.md) (updated with every change; Marketplace notes in `plugin.xml`)
- **Install and use:** [`docs/install.md`](docs/install.md) (install, configuration, limitations, privacy, support)
- **Getting started (Marketplace text):** [`docs/marketplace-getting-started.html`](docs/marketplace-getting-started.html)
- **Develop:** `./gradlew runIde` (sandbox Rider with `sample-project`), `./gradlew test buildPlugin verifyPlugin`. CI runs the same on every push and PR.
- **Release:** bump `version` in `gradle.properties`, rename CHANGELOG "Unreleased" to `## X.Y.Z` and copy it into `plugin.xml` `<change-notes>`, commit, then `git tag vX.Y.Z && git push origin vX.Y.Z`. The release workflow publishes to the Marketplace (needs the `PUBLISH_TOKEN` repo secret).
  Requires JDK 25 and Rider at `/Applications/Rider.app` (or `-Ppipedeck.ideDir=`). The platform smoke tests need
  IntelliJ IDEA: see [`docs/testing.md`](docs/testing.md).
- **Project docs:** `docs/progress.md`, `docs/decisions.md`, `docs/compatibility.md`, `docs/fly-capability.md`,
  `docs/kubernetes-capability.md`, `docs/ai-capability.md`, `docs/testing.md`, and the spec `docs/pipedeck-implementation-plan.md`.

Published on JetBrains Marketplace as "PipeDeck for Concourse CI". MIT licensed (see `LICENSE`).
Not affiliated with or endorsed by the Concourse project.
