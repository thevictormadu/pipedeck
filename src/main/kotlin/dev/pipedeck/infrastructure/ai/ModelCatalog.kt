package dev.pipedeck.infrastructure.ai

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.pipedeck.application.ai.AiCommand
import dev.pipedeck.application.ai.AiPreset
import dev.pipedeck.infrastructure.cli.CommandSpec
import dev.pipedeck.infrastructure.cli.ProcessCommandRunner
import kotlinx.coroutines.*

internal object ModelCatalog {
    private fun JsonElement?.text(): String? =
        this?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

    private fun JsonObject.rows(key: String) = get(key)?.takeIf { it.isJsonArray }?.asJsonArray?.toList().orEmpty()
    private fun JsonObject.obj(key: String) = get(key)?.takeIf { it.isJsonObject }?.asJsonObject

    private fun valid(ids: List<String?>) = ids.filterNotNull().map { it.trim() }
        .filter { it.isNotEmpty() && AiCommand.validModel(it) }.distinct()

    fun parse(preset: AiPreset, output: String): List<String> {
        val json = runCatching { JsonParser.parseString(output) }.getOrNull() ?: return emptyList()
        val root = json.takeIf { it.isJsonObject }?.asJsonObject ?: JsonObject()
        val ids = when (preset) {
            AiPreset.CODEX -> root.rows("models").mapNotNull {
                val model = it.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
                model["slug"].text()?.takeIf { model["visibility"].text() == "list" }
            }
            AiPreset.CLAUDE -> root.obj("response")?.obj("response")?.rows("models").orEmpty()
                .map { it.takeIf { it.isJsonObject }?.asJsonObject?.get("value").text() }
            AiPreset.COPILOT, AiPreset.GEMINI -> {
                val result = root.obj("result") ?: return emptyList()
                val models = result.obj("models")?.rows("availableModels").orEmpty()
                if (models.any()) models.mapNotNull {
                    val model = it.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
                    model["modelId"].text()?.takeUnless { model.obj("_meta")?.get("copilotEnablement").text() == "disabled" }
                } else result.rows("configOptions").filter { it.isJsonObject }.map { it.asJsonObject }
                    .filter { it["category"].text() == "model" || it["id"].text() == "model" }
                    .flatMap { options(it) }
            }
            AiPreset.CUSTOM -> emptyList()
        }
        return valid(ids)
    }

    private fun options(group: JsonObject): List<String> = group.rows("options").filter { it.isJsonObject }
        .flatMap { item ->
            val option = item.asJsonObject
            option["value"].text()?.let { listOf(it) } ?: options(option)
        }

    // These CLIs keep stdin open for the lifetime of a session. Only exchange initialization
    // messages, then stop the process before it receives any user prompt.
    suspend fun handshake(spec: CommandSpec, preset: AiPreset): List<String> = withContext(Dispatchers.IO) {
        val process = ProcessBuilder(listOf(spec.executable.toString()) + spec.args)
            .directory(requireNotNull(spec.workingDir).toFile())
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .apply { environment().putAll(spec.env) }.start()
        try {
            withTimeoutOrNull(spec.timeout.toMillis()) {
                val killer = launch(start = CoroutineStart.UNDISPATCHED) {
                    try { awaitCancellation() } finally { ProcessCommandRunner.killTree(process) }
                }
                try {
                    val input = process.inputStream.bufferedReader(Charsets.UTF_8)
                    val writer = process.outputStream.bufferedWriter(Charsets.UTF_8)
                    var remaining = spec.maxStdoutBytes
                    fun request(message: String, matches: (JsonObject) -> Boolean): String? {
                        writer.write(message + "\n")
                        writer.flush()
                        val line = StringBuilder()
                        while (remaining-- > 0) {
                            val ch = input.read()
                            if (ch < 0) return null
                            if (ch != 10) {
                                line.append(ch.toChar())
                                continue
                            }
                            val raw = line.toString()
                            line.setLength(0)
                            val response = runCatching { JsonParser.parseString(raw).asJsonObject }.getOrNull() ?: continue
                            if (matches(response)) return raw
                        }
                        return null
                    }
                    val reply = if (preset == AiPreset.CLAUDE) {
                        request("""{"type":"control_request","request_id":"models","request":{"subtype":"initialize"}}""") {
                            it["type"].text() == "control_response" && it.obj("response")?.get("request_id").text() == "models"
                        }
                    } else {
                        val init = request("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":1,"clientCapabilities":{}}}""") {
                            it["id"]?.toString() == "1"
                        }
                        if (init == null || !JsonParser.parseString(init).asJsonObject.has("result")) return@withTimeoutOrNull emptyList()
                        val cwd = com.google.gson.JsonPrimitive(spec.workingDir.toString())
                        request("""{"jsonrpc":"2.0","id":2,"method":"session/new","params":{"cwd":$cwd,"mcpServers":[]}}""") {
                            it["id"]?.toString() == "2"
                        }
                    }
                    reply?.let { parse(preset, it) }.orEmpty()
                } finally {
                    killer.cancel()
                }
            }.orEmpty()
        } finally {
            if (process.isAlive) ProcessCommandRunner.killTree(process)
        }
    }
}
