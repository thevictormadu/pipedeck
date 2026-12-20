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
| Plugin range | `sinceBuild=251` (2025.1), no `untilBuild`; Java 21 bytecode, Kotlin API 2.1 (decision 80) | plugin verifier on 2025.1–2026.3; IC 2025.1 runtime via `runIde251` |
| Plugin dependencies | `com.intellij.modules.platform` only (no Rider/Java modules) | `plugin.xml` |

## Plugin verifier, 1.2.0 (18 Dec 2026, prepared, not published)
All **Compatible**, same counts as during 1.1.x development (no new experimental usages): `IC-251.23774.435` (2 deprecated, 2 experimental), `IC-252.23892.409` (2), `IU-253.28294.334` (2), `RD-262.10315.191` (4, 1 scheduled for removal), `IU-263.9005.84` (5, 1 scheduled for removal); no override-only usages (the pods popup menu reads `childActionsOrStubs` instead of calling `getChildren`, which failed `verifyPlugin` and CI). `pipedeck-1.2.0.zip` SHA-256 `5d26bb4dd4406602f5e96a15d27d5b8d3fe5b3002ef1a6c68b4af1f7550e2bb1`.

## Plugin verifier, 1.1.0 (18 Dec 2026, prepared, not published)
All **Compatible**, same counts as 1.0.1 (no new deprecated, experimental or internal usages): `IC-251.23774.435` (2 deprecated, 2 experimental), `IC-252.23892.409` (2), `IU-253.28294.334` (2), `RD-262.10315.191` (4), `IU-263.8311.190` (5). `pipedeck-1.1.0.zip` SHA-256 `6a34730cf6c033823238f984b650240b99394ad48770b6eb9f9683840a1da32b`.

## Plugin verifier, 1.0.1 (17 Dec 2026)
All **Compatible** with only the 263 `com.intellij.dvcs.repo` ignore: `IC-251.23774.435` (2 deprecated, 2 experimental), `IC-252.23892.409` (2), `IU-253.28294.334` (2), `RD-262.10315.191` (4), `IU-263.8311.190` (5). The reworked Terminal packages are no longer referenced (decision 81); 1.0.0 was flagged "Package not found (2)" by the Marketplace on IU-251.29188.72 and IU-252.28539.187.

## Plugin verifier, 1.0.0 with 2025.1+ range (17 Dec 2026)
All **Compatible**, 0 internal API:
- `IC-251.23774.435` (2 deprecated, 2 experimental), `IC-252.23892.409` (2 deprecated),
  `IU-253.28294.334` (2 / 22), `RD-262.10315.191` (4 / 22), `IU-263.8311.190` (5 / 22).
- Ignored: the 263 `com.intellij.dvcs.repo` false positive (below) and, on 2025.1–2025.2, the reworked Terminal packages referenced only by the runtime-guarded `TerminalTabs` (decision 80).
- Runtime: IntelliJ IDEA Community 2025.1 (`./gradlew runIde251`) loads "PipeDeck for Concourse CI (1.0.0)" and its project settings with no errors in idea.log.

## Plugin verifier, 0.1.0-beta.1 (17 Dec 2026)
`./gradlew verifyPlugin` checks Rider and, when installed, IntelliJ IDEA:
- `RD-262.10315.191`: **Compatible**, no internal API (3 internal usages removed in PD-044).
- `IU-263.8311.190`: **Compatible** with one ignored false positive (`verifier-ignored-problems.txt`). In 263, `com.intellij.dvcs.repo.Repository` (the superinterface of Git4Idea's `GitRepository`) moved into the bundled `platform-vcs-plugin`, and the verifier doesn't resolve Git4Idea's new dependency. PipeDeck doesn't reference `com.intellij.dvcs` itself. The ignore line applies to every plugin version (`dev.pipedeck::…`).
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
- Runtime use beyond loading on IDEA 2025.1 (full manual checks were done in Rider 262; IDEA 263 only for tests). The classic Terminal fallback (2025.1–2025.2) is verifier-checked but not tried by hand.
- Light platform tests cannot run on Rider (its backend requires a Solution): see `testing.md`.
