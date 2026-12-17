# Progress

Scope: Phase 0 and Phase 1A only. Phase 1B+ is **not started**.

| Ticket | Status | Evidence |
|---|---|---|
| PD-001..004 environment, scaffold, build | Done | `build`, `test`, `buildPlugin` succeed; see compatibility.md |
| PD-005 main-editor read-only log tab spike | Done (automated smoke on IDEA; manual on Rider pending) | NavigationSmokeTest; runIde loads plugin |
| PD-006 packaging + verifier | Done | zip built; verifier: Compatible on RD-262.10315.191 |
| PD-010 models/status/results | Done | DomainTest |
| PD-011 FakeCiProvider | Done | FakeProviderTest |
| PD-012 Home UI/search/filters/read-unread | Implemented; unit-tested logic, UI **manually unverified** | InboxFilterTest |
| PD-013 detail tabs, history, step tree, View logs | Implemented; UI **manually unverified** | smoke renders detail panel (layout checked via PNG) |
| PD-014 fake streaming log tab | Implemented; buffer/search unit-tested, UI **manually unverified** | LogTest |
| PD-015 settings + states | Implemented; **manually unverified** | |
| PD-016 accessibility/themes/layout | Partial: accessible names, text+icon status, narrow-layout flip; not visually checked | |
| PD-017 tests | 40 unit + 2 platform smoke (IDEA only, incl. offscreen detail/list render) | testing.md |

## Phase 1A gate
Code path exists (Inbox → in-tool-window detail tab → failed step → View logs → main editor tab). Because GUI
interaction cannot be driven from the terminal, the gate is **not yet confirmed** until the manual checklist in
testing.md is run on Rider.

## Deferred / known gaps
UI revision: Inbox/Favourites tabs merged into one Pipelines list with chip filters (see decisions 15-16); unverified visually.
Row redesign (decisions 17-19: job marks, lead text, tags, compact mode, group headers); unverified visually.
Grouping of repeated failures, project/environment filters, ANSI colour, stack-trace links, persisted inbox, live Fly (Phase 1B).
Detail view redesign (decisions 20-22): header toolbar, compact job list, build meta/actions, flat step list with timeline; layout checked offscreen, icons/toolbar unverified in Rider.
Instance groups (decisions 23-26): Group by Pipeline default, instance chips, var facets, auto-expand, recent-builds column; checked offscreen, icons unverified in Rider.
Log tab redesign and empty-log fix (decisions 29-30); settings page registration fixed.
Header declutter (decision 31): view options menu, one-row filters with More, quiet count, DEMO chip, mark-read in ⋮; view-options icon unverified offscreen.
Project/branch focus (decision 32): This project scope, manual linking (menu + dialog), My branch from Git roots; demo web-portal has branch instances.
Row bell replaces the star (decision 33); detail toolbar uses the same outlined/filled bell; favourite and subscription decoupled.
PD-020 Fly capability spike done read-only on owner-approved target (docs/fly-capability.md, synthetic fixtures in src/test/resources/fly/8.3). Phase 1A gate still awaits owner manual confirmation; no Phase 1B code started.
