# Decisions

1. **Build against the local Rider** (`local("/Applications/Rider.app")`, override with `-Ppipedeck.ideDir=`). No download needed; guarantees the API matches the target IDE.
2. **`sinceBuild=262`, no `untilBuild`**; JDK 25 toolchain to match the IDE runtime.
3. **Platform-only plugin** (`com.intellij.modules.platform`) so it is not tied to Rider and can later be tested on IDEA.
4. **Package/ID `dev.pipedeck` is a placeholder** pending owner confirmation.
5. **Single Gradle module**; layers by package: `domain`, `application`, `infrastructure`, `ui`.
6. **Navigation**: pipeline details = closable tabs inside the tool window (tab ✕ via `canCloseContents="true"`) (deduplicated by stable pipeline id); logs = read-only tabs in the main editor (deduplicated per stream). Home tab is non-closable.
7. **Log viewer** is a platform viewer editor with a bounded buffer (10k lines / 5 MiB / 8192 chars per line). ANSI/OSC/control characters are **stripped, not coloured**; clickable stack-trace links are deferred.
8. **Stop stream** only stops local observation (tooltip says so). Saving a log needs a sensitivity confirmation.
9. **Demo only**: no network, no CLI, no credentials. A clearly labelled "Simulate Activity" action and settings checkbox drive fake transitions; demo subscriptions are seeded once.
10. **Persistence**: favourites/subscriptions in workspace file; app settings in non-roaming `pipedeck.xml`. Inbox is in memory in 1A.
11. **Identity**: server-id wins, otherwise name + canonical instance vars (lossless, `1` ≠ `"1"`); a local target alias is never part of identity.
12. **Deferred**: repeated-failure grouping, "My Project"/environment filters (need Git/K8s mapping), multi-select status filters in the UI (model supports sets).
13. **Platform smoke test** runs only when an IDEA install is supplied; Rider excluded (see testing.md).
14. Repository: `git init` inside `pipedeck/` (its parent folder holds only the spec).
15. **Single list instead of Inbox + Pipelines + Favourites tabs.** Sorted by "Recently updated" the Pipelines list is the inbox; unread (from the inbox reducer) is shown per pipeline and opening a pipeline marks it read. Scope chip: All / Favourites / Subscribed / Unread. The tool window "PipeDeck" id label is hidden (client property `HideIdLabel`).
16. Filter chips are custom (`FilterChip`): dimmed "Label ▾" when unset; value with ✕ when set.
17. **Pipeline row design.** Title line: name (middle-ellipsis), unread dot, instance-variable tags (dropped first when narrow), quiet relative time, star (shown only when pinned, hovered or selected). Detail line: status pill (icon + text), lead text (failing build + failed step, or longest-running build with elapsed time and "+N more"), and one mark per job whose *shape* carries status (dot/cross/ring/square/dash). Failed rows get a 3px left accent strip in addition to the pill. Running times repaint every 5s while visible.
18. **Compact mode** (Settings › Appearance): one line per pipeline with an icon-only pill.
19. **Group chip** (None / Status / Team) adds non-selectable header rows; status groups are Needs attention, Running, Healthy, Other. Grouping is not reset by "Reset filters". Missing favourites go under "Unavailable".
20. **Detail view layout.** Header: name + tags, toolbar (Pin, Subscribe, Refresh, Copy name), "team · refreshed HH:MM" (stale warning), status pill + one-line summary. Body: compact grouped job list (auto-selects failed > running > first; auto-fitted to its rows in narrow mode unless the user moves the divider) and a build pane (title + build picker, status pill + started/took/age, newer-build banner, View Logs / Jump to failed step / copy build ID, capability note).
21. **Steps are a flat, indented list** (`StepList`) rather than a tree: DefaultTreeUI cannot paint full-width rows, which the failure accent, timeline bar and right-aligned durations need. Chevrons/Left/Right collapse; Enter/double-click open logs. The timeline bar is hidden below 420px.
22. **Offscreen snapshot checks.** The IDEA smoke test paints the detail and list panels at 320/900px and can save PNGs (`-Ppipedeck.snapshotDir=`). Icons do not render headless and the theme is light, so this checks layout only.
23. **Group by Pipeline is the default.** Instances of the same pipeline (provider, server, team, name) collapse under one header with "N · k running" and a red "k failing" alert. Headers toggle with click/Enter/Left/Right; a collapsed group auto-expands when a member newly needs attention. A single instance without vars stays a plain row. Collapse state is in memory only.
24. **Semantic instance chips.** phase/stage → upper-case (indigo), pr → "PR #n" (teal), prod-like env → upper-case (failure tint); other vars → "k: v". Text always carries the meaning; in the detail view chips sit on the line below the title.
25. **Facet chips derived from instance vars** (max 3, ordered by frequency). PR-like keys and keys with >6 values offer Has/No; others list values. A facet that disappears drops its selection.
26. **Recent-builds column at ≥900px** replaces the build dropdown (hover shows a logs icon). Skipped from the reference UI: pause/trigger/run (read-only plugin), Kubernetes/Helm menus, exclude-by-pattern toggles (hide failures), List/Tree toggle.
27. **Detail tab titles use the short chips** ("checkout-api · CI · PR #40"), capped at 32 characters by shortening the name, never the chips; the tooltip keeps team / full name.
28. **Group hierarchy cue.** Members are indented 28px and joined by a vertical guide under the header chevron; their failure strip is drawn on the guide (the list edge belongs to top-level rows); separators between members are inset, and only the last member has a full-width separator, closing the group.
