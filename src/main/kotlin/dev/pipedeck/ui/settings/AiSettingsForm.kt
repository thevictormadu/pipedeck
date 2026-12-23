package dev.pipedeck.ui.settings

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.*
import com.intellij.ui.layout.ComponentPredicate
import com.intellij.ui.layout.not
import com.intellij.ui.layout.selected
import dev.pipedeck.application.ai.AiCommand
import dev.pipedeck.application.ai.AiPreset
import dev.pipedeck.application.settings.AppSettings
import dev.pipedeck.application.settings.ProjectSettings
import dev.pipedeck.infrastructure.ai.AiCli
import dev.pipedeck.infrastructure.ai.AiConfig
import dev.pipedeck.infrastructure.ai.AiEvent
import dev.pipedeck.infrastructure.cli.Executables
import dev.pipedeck.infrastructure.cli.ProcessCommandRunner
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import java.time.Duration

/**
 * AI Summary settings (decision 76): off by default; a CLI preset, its executable, an optional model (empty = the
 * CLI's default) with a "Select…" list from the CLI, a custom argument template, and a Test that sends no log.
 */
internal class AiSettingsForm(private val s: AppSettings.State) {
    private val enabled = JBCheckBox("Offer \"Summarise with AI\" for failed builds, build and pod logs, and events")
    private val preset = ComboBox(AiPreset.entries.toTypedArray())
    private val pathField = ExecutableField.create("AI command-line tool") {
        (preset.selectedItem as AiPreset).executable.takeIf { it.isNotBlank() }
            ?.let { (Executables.resolve(it, null) as? Executables.Resolution.Found)?.path?.toString() }
    }
    private val modelField = JBTextField().apply { emptyText.text = "CLI default" }
    private val loading = com.intellij.ui.components.JBLabel()
    private var fetching = false
    private val argsField = JBTextField().apply { emptyText.text = "--model {model}" }
    private lateinit var detected: javax.swing.JEditorPane
    private lateinit var testResult: javax.swing.JEditorPane
    private val cli = AiCli(ProcessCommandRunner(maxConcurrent = 1, maxStreams = 1), timeout = Duration.ofSeconds(60))

    fun build(panel: Panel) = with(panel) {
        row {
            cell(enabled).bindSelected(s::aiEnabled)
                .comment("Off by default. Runs your own AI command-line tool; PipeDeck has no AI service of its own.")
        }
        val on = enabled.selected
        val custom = object : ComponentPredicate() {
            override fun invoke() = preset.selectedItem == AiPreset.CUSTOM
            override fun addListener(listener: (Boolean) -> Unit) = preset.addActionListener { listener(invoke()) }
        }
        indent {
            row("AI command:") {
                cell(preset).bindItem({ s.aiPreset }, { s.aiPreset = it ?: AiPreset.COPILOT })
                    .applyToComponent {
                        renderer = com.intellij.ui.dsl.listCellRenderer.textListCellRenderer<AiPreset> { p ->
                            p?.let { it.label + if (it != AiPreset.CUSTOM && !it.verified) " (flags not verified)" else "" }
                        }
                        addActionListener { detect() }
                    }
            }.enabledIf(on)
            row("Executable:") {
                cell(pathField).bindText(s::aiExecutable).columns(COLUMNS_LARGE)
            }.enabledIf(on)
            row("") { detected = comment("", MAX_LINE_LENGTH_WORD_WRAP).align(AlignX.FILL).resizableColumn().component }.enabledIf(on)
            row("Arguments:") {
                cell(argsField).bindText(s::aiArgsTemplate).columns(COLUMNS_LARGE)
                    .comment("Split on spaces (use double quotes to group). <code>{model}</code> is replaced by the model, or dropped with the flag before it when the model is empty. " +
                        "The prompt is always sent on standard input, never as an argument. PipeDeck cannot switch a custom command's tools off.")
            }.enabledIf(on).visibleIf(custom)
            row("Model:") {
                cell(modelField).bindText(s::aiModel).columns(COLUMNS_MEDIUM)
                    .validationOnInput { if (!AiCommand.validModel(it.text)) error("Letters, digits and . _ : / @ + - only") else null }
                link("Select…") { selectModel(it.source as java.awt.Component) }
                    .applyToComponent { toolTipText = "Load models from the selected CLI" }
                    .visibleIf(!custom)
                cell(loading).visibleIf(!custom)
            }.enabledIf(on).rowComment("Leave empty to use the CLI's default model (no model flag is passed).")
            row {
                button("Test") { test() }.comment("Sends a fixed one-line prompt with no log, to check the command, sign-in and model.")
            }.enabledIf(on)
            row("") { testResult = comment("", MAX_LINE_LENGTH_WORD_WRAP).align(AlignX.FILL).resizableColumn().component }
            row {
                button("Ask Again Before Sending") {
                    ProjectManager.getInstance().openProjects.forEach { ProjectSettings.getInstance(it).state.aiConsent = false }
                    testResult.text = "Each open project will show what is sent and ask again on its next summary."
                }.comment("Resets the per-project consent.")
            }.enabledIf(on)
            row {
                comment(
                    "What is sent: a masked excerpt of the log you choose (lines around errors plus the last lines, at most about 60 KB) with a fixed prompt, on the command's standard input. " +
                        "Tokens, passwords, keys and similar values are masked first (best effort; the first request in each project shows the exact text). " +
                        "The command runs once in an empty temporary folder with its tools switched off where the CLI allows it (Copilot: <code>--available-tools=</code>), " +
                        "with a 2-minute limit. PipeDeck stores neither the excerpt nor the answer. Your CLI's own data handling and account terms apply.",
                    MAX_LINE_LENGTH_WORD_WRAP,
                )
            }
        }
        detect()
    }

    private fun config() = AiConfig(preset.selectedItem as AiPreset, pathField.text.trim(), modelField.text.trim(), argsField.text)

    private fun selectModel(anchor: java.awt.Component) {
        if (fetching) return
        val c = config()
        if (c.preset == AiPreset.CUSTOM) return
        fetching = true
        loading.text = "Loading…"
        background {
            val models = try {
                cli.models(c)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
            ui {
                fetching = false
                loading.text = ""
                val current = config()
                if (anchor.isShowing && enabled.isSelected && current.preset == c.preset &&
                    current.executable == c.executable) {
                    val message = if (models.isEmpty()) "Couldn’t load models. Check the CLI or enter a model manually." else null
                    showModels(anchor, c.preset, models, message)
                }
            }
        }
    }

    private fun showModels(anchor: java.awt.Component, p: AiPreset, models: List<String>, message: String?) {
        val items = listOf(DEFAULT) + models
        val step = object : com.intellij.openapi.ui.popup.util.BaseListPopupStep<String>("${p.label} Models", items) {
            override fun onChosen(selectedValue: String, finalChoice: Boolean): com.intellij.openapi.ui.popup.PopupStep<*>? {
                modelField.text = if (selectedValue == DEFAULT) "" else selectedValue
                return FINAL_CHOICE
            }
        }
        step.defaultOptionIndex = items.indexOf(modelField.text.trim().ifEmpty { DEFAULT }).coerceAtLeast(0)
        JBPopupFactory.getInstance().createListPopup(step).apply { if (message != null) setAdText(message, javax.swing.SwingConstants.LEFT) }
            .showUnderneathOf(anchor)
    }

    private fun detect() {
        val c = config()
        if (!::detected.isInitialized) return
        if (c.preset == AiPreset.CUSTOM) { detected.text = "Absolute path to the command."; return }
        pathField.emptyText.text = c.preset.executable
        detected.text = "Looking for ${c.preset.executable}…"
        background {
            val text = when (val r = Executables.resolve(c.preset.executable, null)) {
                is Executables.Resolution.NotFound -> "${c.preset.executable} was not found on PATH; install ${c.preset.label} or enter its absolute path."
                is Executables.Resolution.Found -> {
                    val v = cli.version(r.path)
                    "Leave empty to use the detected ${esc(r.path.toString())}" + (v?.let { " (${esc(it)})" } ?: "")
                }
            }
            val warn = if (!c.preset.verified) "<br>PipeDeck's flags for this CLI follow its documentation and were not verified on this machine." else ""
            val tools = if (!c.preset.toolsDisabled) "<br>This CLI's tools cannot be fully switched off, so PipeDeck asks before every request." else ""
            ui { if (config().preset == c.preset) detected.text = text + warn + tools }
        }
    }

    private fun test() {
        val c = config()
        testResult.text = "Running ${esc(c.preset.label)}…"
        background {
            val events = cli.run(c, "Reply with the single word OK. You have no tools; do not use any.").toList()
            val failure = events.filterIsInstance<AiEvent.Failed>().firstOrNull()
            val answer = events.filterIsInstance<AiEvent.Text>().joinToString("") { it.text }.trim()
            val text = if (failure != null) "<b>Failed:</b> " + esc(failure.message).replace("\n", "<br>") + (failure.hint?.let { "<br>" + esc(it) } ?: "")
                else "Answered with model ${esc(c.modelLabel)}: <code>${esc(answer.take(200))}</code>"
            ui { testResult.text = text }
        }
    }

    private fun esc(s: String) = StringUtil.escapeXmlEntities(s)
    private fun background(work: suspend () -> Unit) = ApplicationManager.getApplication().executeOnPooledThread { runBlocking { work() } }
    private fun ui(f: () -> Unit) = ApplicationManager.getApplication().invokeLater(f, ModalityState.any())

    private companion object { const val DEFAULT = "CLI default (empty)" }
}
