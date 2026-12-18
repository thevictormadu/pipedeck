# Fly capability spike (PD-020)

Date: 2026-12-17. Read-only commands only, against the owner-approved target alias `runway`
(a production Concourse; owner approved read-only use). No write commands (`set-pipeline`, `trigger-job`,
`pause-*`, `sync`, etc.) were run. Raw output stayed in `/tmp` and was deleted; committed fixtures in
`src/test/resources/fly/8.3/` are **synthetic**, with the structure of the real responses but no real names, URLs or IDs.

## Versions
- fly 8.3.1 (Homebrew, `/opt/homebrew/bin/fly`); server 8.3.4.
- Every networked command prints a version-mismatch **warning on stderr** (`fly version (8.3.1) is out of sync
  with the target (8.3.4)…`) but exits 0. The runner must treat stderr as diagnostics, not failure, and must never
  run the suggested `fly sync` (it replaces the binary).

## Commands and structured output

| Command | `--json` | Time | Notes |
|---|---|---|---|
| `fly targets` | no | local | Reads `~/.flyrc` only: alias, URL, team, token expiry. Tokens are not printed. |
| `fly -t T status` | no | <1s | "logged in successfully" when the token is valid. |
| `fly -t T userinfo --json` | yes | <1s | `teams: {team: [roles]}`; user had `member` on 2 teams. |
| `fly -t T pipelines --json` | yes | 0.7s | 217 pipelines (one team). Fields below. **No build status.** |
| `fly -t T jobs -p REF --json` | yes | 0.55s | Per pipeline only. `finished_build`, `next_build` (running), `transition_build`, `groups`. |
| `fly -t T builds --current-team -c N --json` | yes | 0.5s | Team-wide recent builds; 300 builds ≈ 117 KB ≈ 17 h of activity. Also `--since/--until`, `-j PIPELINE/JOB`, `-p`. |
| `fly -t T watch -b ID` | no | 0.7s (finished) | Text stream: ANSI colour, **CRLF** line endings, last line is the status word. `-t` prefixes local timestamps. |
| `fly -t T curl /api/v1/jobs` | JSON | 10s | GET; returns every job visible across **all** teams (≈10.5k jobs, 11 MB). Too heavy to poll. |
| `fly -t T curl /api/v1/teams/X/jobs` | — | — | 404: there is no team-wide jobs endpoint. |

### Pipeline JSON
`id` (int), `name`, `instance_vars` (object; may be absent), `paused`, `paused_by?`, `paused_at?` (epoch s),
`public`, `archived`, `groups?` (`[{name, jobs[]}]`), `team_name`, `parent_build_id?`, `parent_job_id?`,
`last_updated` (epoch s). 214 of 217 pipelines were instanced, in 60 instance groups; instance-var keys seen:
`phase`, `pr`, `target`, `type`; all values were strings. 21 paused, 0 archived (archived need `--include-archived`).

### Job JSON
`id`, `name`, `team_name`, `pipeline_id`, `pipeline_name`, `pipeline_instance_vars`, `has_new_inputs?`, `groups`
(string list), `next_build` (null unless running/pending), `finished_build?`, `transition_build?`, `inputs`
(`{name, resource, trigger}`), `outputs?` (`{name, resource}`), `paused?`. A job that never ran has no `finished_build`.

### Build JSON
`id` (global, used by `watch -b`), `name` (per-job build number, a **string**), `status`
(`pending` | `started` | `succeeded` | `failed` | `errored` | `aborted`), `api_url`, `job_name?`, `resource_name?`
(resource **check** builds have no job; filter them out), `pipeline_id`, `pipeline_name`, `pipeline_instance_vars?`,
`start_time?`/`end_time?` (epoch s; absent while pending / running), `created_by?`, `rerun_of?`, `rerun_number?`.

### Instanced pipeline reference
`-p` accepts `name/key:value,key:value` (verified with `jobs -p`). Build it from parsed `instance_vars`, pass as one
argv element, never through a shell.

### `watch` exit codes (observed)
succeeded → 0, failed → **201**. Errored/aborted not observed. Do not derive status from the exit code; take it from
the API (`builds`/`jobs`) and use the stream only for log text.

## Consequences for Phase 1B (proposal)
- **List refresh = 2 processes**: `pipelines --json` + `builds --current-team --json` (bounded count / `--since`).
  Pipeline status comes from the newest build per job seen in the feed; pipelines with no recent builds show their
  last known state or "no recent activity", never a guessed success.
- **Detail open = 1 process**: `jobs -p REF --json` for exact per-job state, then `builds -j REF/JOB -c N` for history.
- Per-pipeline `jobs` polling (217 processes / ~2 min) and `curl /api/v1/jobs` (11 MB) are rejected for polling.
- Team selection uses `userinfo --json` teams; multi-team means one `pipelines`/`builds` pair per team.
- Runner: argv only, timeouts, stderr captured separately, ignore known version warning, `NO_COLOR`/ANSI handled by
  our log buffer.

## Open
- `watch` behaviour while a build is running, and on disconnect/expired token (PD-030).
- Exit codes and output for expired token / unknown target / network failure (PD-022).
- Structured step events (`/api/v1/builds/ID/plan`, `/events`) are a Phase 1D spike (PD-040).

## PD-040 structured steps spike (17 Dec 2026, runway, read-only GETs via `fly curl`)

Builds: one running (put waiting on a lock), one failed (put failed), one errored (missing task input).

| Request | Result |
|---|---|
| `fly -t T curl /api/v1/builds/ID/plan` | JSON, ~0.75 s, 3–8 KB. `schema: exec.v2`; tree of `{id, <kind>}` nodes: `do`, `in_parallel{steps}`, `try`, `retry`, `timeout`, `across`, hooks `on_success/on_failure/on_abort/on_error/ensure {step, <hook>}`, leaves `get/put/task/check/load_var/set_pipeline` with `name`, `type`, `resource`, `image_get_plan`/`image_check_plan`. A put's implicit get is its `on_success` hook. |
| `fly -t T curl /api/v1/builds/ID/events -- -sN` | Server-sent events, replayed from the start then followed while running. Finished builds end with `event: end`, but curl keeps the connection open, so the caller must stop on `end`. 1.4 MB / 8,285 log events for a failed build in ~2 s; a running build sent 4.5 MB in 15 s. |

Events (`data.event`, versioned): `status`, `initialize[-get/-put/-task/-check]`, `start[-get/-put/-task]`, `finish[-get/-put/-task]` (`exit_status` or `succeeded`), `error` (`message`), `log` (`origin.source` stdout/stderr, `payload`), `image-get`, `image-check`, `selected-worker`, `streaming-volume`. All carry `origin.id` and a Unix `time`.

Findings:
- **Step attribution is exact.** Every event's `origin.id` maps to a plan node once hooks are walked. The only extra IDs are `TASKID/image-get` and `TASKID/image-check` (task images resolved at run time), which belong under their task. So per-step status, durations, errors and per-step logs are available, including hooks and parallel steps.
- **The events stream is what `fly watch` reads**, so one stream could carry both the log and the step tree.
- **Sensitive fields:** `initialize-task`/`start-task` carry the task `config` (params can hold values), and other events name workers and volumes. PipeDeck must parse only origin, time, status, exit code, error message and log payload, and never store or display the rest.
- **Token exposure:** `fly curl` runs the system `curl` with `Authorization: Bearer …` in its arguments (verified by presence, value not printed). While it runs, the token is visible to anything that can list processes. On a single-user Mac that is the same user who can already read `~/.flyrc`. On shared machines, other users can see it. `fly watch` does not expose it.
- Sanitised fixtures: `plan-failed.json`, `plan-errored.json`, `events-failed.txt`, `events-errored.txt` (synthetic names and IDs, relative times, 3 synthetic log lines per step, no configs, workers or versions).

## Git resources (PD-051, Fly 8.3.1 / server 8.3.4)
| Request | Result |
|---|---|
| `fly -t T resources -p P [--team T] --json` | Keys `build, icon, last_checked, name, pipeline_id, pipeline_instance_vars, pipeline_name, team_name, type`. **No `source` (no repository URL).** |
| `fly -t T resource-versions -r P/R -c N [--team T] --json` | ~0.6 s. `id, enabled, version{ref}` (full 40-char SHA for `git`), `metadata[{name,value}]`: `commit, author, author_date` (`yyyy-MM-dd HH:mm:ss Z`), `branch, message, tags, url` (commit web URL). **No detection timestamp.** |

The repository is derived from the metadata `url`; only metadata names PipeDeck needs (branch, author_date, url) are read, never messages or authors.

## Writes, resources and check builds (decisions 83–84, Fly 8.3.1 / server 8.3.4, runway read-only probes)
| Command | Flags used | `--team` |
|---|---|---|
| `pause-pipeline` / `unpause-pipeline` | `-p REF` | yes |
| `pause-job` / `unpause-job` | `-j P/J` | yes |
| `check-resource` | `-r P/R` (waits; last line is the check status) | yes |
| `pin-resource` | `-r P/R -v KEY:VALUE` (matches the given fields; latest if several match) | **no** |
| `unpin-resource` | `-r P/R` | **no** |

- `fly resources --json`: `name, type, icon, last_checked, pipeline_id, pipeline_name, team_name, build` (+ `pinned_version`, `pin_comment`, `pinned_in_config` when pinned). `build` is the last check build `{id, name:"check", status, start_time, end_time, plan}`; PipeDeck never reads `plan`.
- `fly watch -b <check build id>` replays a check's log (`initializing check: …`, `selected worker: …`, then the status).
- `fly resource-versions --json`: `{id, version{…}, metadata[{name,value}], enabled}`; Git versions have `version.ref`.
- `fly jobs --json`: `inputs: [{name, resource, trigger}]`; `paused` is omitted when false.

## Concourse API for build commits (decision 86, server 8.3.4, runway read-only probes)
- `GET /api/v1/builds/{id}/resources` → `{inputs:[{name, version, pipeline_id, first_occurrence}], outputs}`. Inputs are empty for builds of teams the user is not a member of.
- Version shapes: git `{ref: SHA}`; git with tag filter `{commit: SHA, ref: TAG}`; pull-request `{commit, pr, state, ...}`. Git-backed `pool` locks also have SHA refs (excluded by type).
- `GET /api/v1/teams/T/pipelines/P/resources/R/versions?filter=k:v&...&vars=JSON&limit=1` → version with `metadata` (`commit, author, author_date "2026-10-26 16:30:06 +0000", committer, branch, message, tags, url`).
- `~/.flyrc` targets: `api`, `team`, `token{type: bearer, value}`, optional `insecure`, `ca_cert`.
