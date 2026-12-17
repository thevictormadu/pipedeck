package dev.pipedeck.application.ai

/**
 * AI command-line tools PipeDeck can ask for a summary (decision 76). The prompt always goes on stdin, never in
 * argv; [toolsDisabled] means the preset's flags remove every tool (verified live only where [verified]).
 */
enum class AiPreset(
    val label: String,
    val executable: String,
    val models: List<String>,
    val toolsDisabled: Boolean,
    val verified: Boolean,
) {
    COPILOT("GitHub Copilot CLI", "copilot",
        listOf("auto", "claude-sonnet-5.5", "claude-haiku-5.5", "claude-opus-5.5", "gpt-6.2-sol", "gpt-6-luna", "gpt-5.3-codex"),
        toolsDisabled = true, verified = true),
    CLAUDE("Claude Code", "claude", listOf("sonnet", "opus", "haiku"), toolsDisabled = true, verified = false),
    GEMINI("Gemini CLI", "gemini", listOf("gemini-2.5-pro", "gemini-2.5-flash"), toolsDisabled = false, verified = false),
    CODEX("OpenAI Codex CLI", "codex", listOf("gpt-5-codex", "gpt-5"), toolsDisabled = false, verified = false),
    CUSTOM("Custom command", "", emptyList(), toolsDisabled = false, verified = false);

    companion object {
        const val MODEL_PLACEHOLDER = "{model}"
    }
}

object AiCommand {
    /** Argument list for [preset]; a blank [model] adds no model flag so the CLI uses its own default. */
    fun args(preset: AiPreset, model: String, customTemplate: String = ""): List<String> {
        val m = model.trim()
        return when (preset) {
            // Piped stdin is the whole prompt; -p would ignore stdin. No tools, no custom instructions, no MCP, no history sync.
            AiPreset.COPILOT -> listOf("-s", "--no-color", "--no-custom-instructions", "--no-ask-user", "--available-tools=",
                "--disable-builtin-mcps", "--sync-session=off", "--no-auto-update") + opt("--model", m)
            AiPreset.CLAUDE -> listOf("-p", "--output-format", "text", "--tools", "", "--strict-mcp-config") + opt("--model", m)
            AiPreset.GEMINI -> opt("-m", m)
            AiPreset.CODEX -> listOf("exec", "--sandbox", "read-only", "--skip-git-repo-check", "--color", "never") + opt("-m", m) + "-"
            AiPreset.CUSTOM -> custom(customTemplate, m)
        }
    }

    private fun opt(flag: String, value: String) = if (value.isEmpty()) emptyList() else listOf(flag, value)

    /** Splits a template on whitespace (double quotes group); `{model}` and the flag before it drop out when the model is blank. */
    fun custom(template: String, model: String): List<String> {
        val tokens = split(template)
        val out = ArrayList<String>()
        for (t in tokens) {
            if (AiPreset.MODEL_PLACEHOLDER in t) {
                if (model.isEmpty()) { if (out.lastOrNull()?.startsWith("-") == true && t == AiPreset.MODEL_PLACEHOLDER) out.removeAt(out.lastIndex) }
                else out += t.replace(AiPreset.MODEL_PLACEHOLDER, model)
            } else out += t
        }
        return out
    }

    fun split(s: String): List<String> {
        val out = ArrayList<String>()
        val cur = StringBuilder()
        var quoted = false
        var has = false
        for (c in s) {
            when {
                c == '"' -> { quoted = !quoted; has = true }
                c.isWhitespace() && !quoted -> { if (has) { out += cur.toString(); cur.clear(); has = false } }
                else -> { cur.append(c); has = true }
            }
        }
        if (has) out += cur.toString()
        return out
    }

    /** Model names are passed as one argv element; refuse anything that could be read as another flag. */
    fun validModel(model: String): Boolean = model.isBlank() || Regex("[A-Za-z0-9][A-Za-z0-9._:/@+-]{0,99}").matches(model.trim())
}
