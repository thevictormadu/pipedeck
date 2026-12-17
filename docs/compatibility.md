# Compatibility (verified on the development machine)

| Item | Value | How verified |
|---|---|---|
| OS | macOS arm64 | `uname` |
| Target IDE | JetBrains Rider 2026.2.2, build `RD-262.10315.191` | installed in `/Applications`; plugin loads in `runIde` (idea.log: "Loaded custom plugins: PipeDeck") |
| Also installed | IntelliJ IDEA 2026.3.1 (`IU-263.8311.190`) | used only for the platform smoke test |
| JDK | Temurin 25 (Rider's JBR is 25.0.4) | `jvmToolchain(25)` builds |
| Gradle | 9.9.2 via wrapper | wrapper |
| Kotlin | 2.4.21 | build |
| IntelliJ Platform Gradle Plugin | 2.20.1 | build |
| Plugin range | `sinceBuild=262`, no `untilBuild` | plugin verifier |
| Plugin dependencies | `com.intellij.modules.platform` only (no Rider/Java modules) | `plugin.xml` |

## Plugin verifier, 0.1.0-beta.1 (17 Dec 2026)
`./gradlew verifyPlugin` checks Rider and, when installed, IntelliJ IDEA:
- `RD-262.10315.191`: **Compatible**, no internal API (3 internal usages removed in PD-044).
- `IU-263.8311.190`: **Compatible** with one ignored false positive (`verifier-ignored-problems.txt`). In 263, `com.intellij.dvcs.repo.Repository` (the superinterface of Git4Idea's `GitRepository`) moved into the bundled `platform-vcs-plugin`, and the verifier doesn't resolve Git4Idea's new dependency. PipeDeck doesn't reference `com.intellij.dvcs` itself. The ignore line is pinned to the plugin version: update it when bumping `version`.
- Remaining non-blocking warnings: deprecated/experimental API from overriding `ToolWindowFactory` and `EditorTabTitleProvider` default methods, `FileSaverDescriptor` ctor, `FileEditorManager.openFile(VirtualFile, Boolean)` (263).
- ZIP contents checked: plugin jar (classes, icons, plugin.xml, bundle) and searchable options only; no local configs, no bundled Kotlin stdlib.

## Plugin verifier, earlier (Phase 1A)
Against `RD-262.10315.191`: **Compatible**. No compatibility problems. Remaining warnings: deprecated-API bridges on
`ToolWindowFactory.isApplicable/isDoNotActivateOnStart`, `FileSaverDescriptor` ctor and
`EditorTabTitleProvider.getEditorTabTooltipText`; experimental `ToolWindowFactory.getIcon/getAnchor`
(these come from overriding default interface methods; non-blocking).

## Tooling observed (from `--version`/`--help` only; no server contacted)
- Fly CLI 8.3.1: `--json` is offered by `pipelines`, `jobs`, `builds`, `userinfo`; `get-pipeline` has `-j/--json`;
  `watch` and `status` have **no** JSON option (log streaming must be treated as text).
- kubectl v1.36.1 present (unused in 1A).
- Git 2.54.0.

## Not verified
- Anything against a live Concourse server, Kubernetes or Git integration (Phase 1B+).
- Other IDEs/versions (only Rider 262 for runtime; IDEA 263 only for tests).
- Light platform tests cannot run on Rider (its backend requires a Solution): see `testing.md`.
