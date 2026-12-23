# AI summary capability (decision 76)

PipeDeck does not include an AI service. It runs the AI command-line tool you already use, once per request, with a masked log excerpt on standard input.

## Presets

| Preset | Executable | Arguments PipeDeck passes | Tools | Verified |
|---|---|---|---|---|
| GitHub Copilot CLI | `copilot` | `-s --no-color --no-custom-instructions --no-ask-user --available-tools= --disable-builtin-mcps --sync-session=off --no-auto-update [--model M]` | none | live, 1.0.128 |
| Claude Code | `claude` | `-p --output-format text --tools "" --strict-mcp-config [--model M]` | none (per docs) | no |
| Gemini CLI | `gemini` | `[-m M]` | not restricted, so asked every time | no |
| Codex CLI | `codex` | `exec --sandbox read-only --skip-git-repo-check --color never [-m M] -` | sandboxed read-only, so asked every time | no |
| Custom | any | your template; `{model}` and the flag before it are dropped when the model is empty | not restricted, so asked every time | no |

An empty model always means "no model flag": the CLI uses its own default.

## Copilot CLI findings (spike, 1.0.128)
- `-p TEXT` ignores stdin. Piped stdin without `-p` is used as the whole prompt, so the log never appears in `ps` output.
- `--available-tools=` (empty) removes every tool. The JSON event stream showed no tool calls and no files were written.
  - The model can still write text that looks like a tool call, so the prompt says it has no tools and that the log is untrusted.
- An invalid model exits 1 with `Model "X" is not available`; PipeDeck shows a model hint.
- “Select…” queries the configured CLI on demand. Copilot and Gemini use ACP session initialization, Claude Code uses its JSON initialization response, and Codex uses `debug models`. Discovery sends no prompt or build log. Custom commands use manual model entry only.
- `copilot` is a `#!/usr/bin/env node` script. PipeDeck adds the executable's directory and common install directories to the child's `PATH` (an IDE started from the Dock may not have the shell's `PATH`).
- Copilot keeps its own local session record under `~/.copilot`. `--sync-session=off` prevents account sync. PipeDeck cannot stop the CLI's local record.
- An organisation policy note about disabled MCP servers can appear in the CLI's events. It is harmless.

## What is sent
1. The loaded log lines are masked first (`LogRedactor`). This is best effort, so the first request in each project shows the exact text.
2. Excerpt (`LogExcerpt`): ±20 lines around error-looking lines plus the last 300 lines, with `… N lines omitted …` markers, about 60 KB at most. The newest lines win.
3. A fixed prompt per source (build, pod log, events) with a context header, wrapped in untrusted-log markers. A log cannot forge those markers.

## What is not done
- No tools, no project directory (the working directory is a fresh empty temp folder, deleted afterwards), no retry, no background or automatic summaries.
- Nothing is stored: not the excerpt, not the answer. No telemetry.
- The answer is shown as escaped HTML with no links or images, so nothing is fetched.
