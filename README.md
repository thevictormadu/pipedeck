# PipeDeck for Concourse CI

![PipeDeck logo](docs/images/logo-sheet.png)

Read-only Concourse monitor for JetBrains IDEs: a **job/build monitor beta**. It lists pipelines (all teams you choose),
shows jobs and build history, notifies on failures of subscribed jobs, and streams exact build logs into editor tabs.
It uses your existing `fly` login and never logs in, syncs or changes anything. Structured per-step status is not
available for Fly builds (see `docs/install.md` → Known limitations).

- **What changed:** [`CHANGELOG.md`](CHANGELOG.md) (updated with every feature; Marketplace notes in `plugin.xml`)
- **Install and use:** [`docs/install.md`](docs/install.md) (ZIP install, configuration, compatibility, limitations, privacy, support)
- **Develop:** `./gradlew runIde` (sandbox Rider with `sample-project`), `./gradlew test buildPlugin verifyPlugin`.
  Requires JDK 25 and Rider at `/Applications/Rider.app` (or `-Ppipedeck.ideDir=`). The platform smoke test needs
  IntelliJ IDEA: see `docs/testing.md`.
- Project docs: `docs/progress.md`, `docs/decisions.md`, `docs/compatibility.md`, `docs/fly-capability.md`, `docs/testing.md`,
  and the spec `docs/pipedeck-implementation-plan.md`.

Published on JetBrains Marketplace as "PipeDeck for Concourse CI". MIT licensed (see `LICENSE`).
