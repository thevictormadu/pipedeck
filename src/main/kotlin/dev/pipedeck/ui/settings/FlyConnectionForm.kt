package dev.pipedeck.ui.settings

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.CollectionComboBoxModel
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.*
import com.intellij.ui.layout.ComponentPredicate
import com.intellij.util.ui.UIUtil
import dev.pipedeck.application.settings.AppSettings
import dev.pipedeck.application.settings.DataSource
import dev.pipedeck.infrastructure.cli.ProcessCommandRunner
import dev.pipedeck.infrastructure.fly.*
import kotlinx.coroutines.runBlocking
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Fly part of the Connection settings: executable, saved target and team, plus an explicit, read-only
 * "Test Connection". Targets come from `fly targets` (local); nothing here logs in or edits ~/.flyrc.
 */
internal class FlyConnectionForm(private val s: AppSettings.State) {
    private val pathField = JBTextField()
    private val targetModel = CollectionComboBoxModel<String>()
    private val targetBox = ComboBox(targetModel)
    private val teamField = JBTextField()
    private val targetInfo = JBLabel().apply { foreground = UIUtil.getContextHelpForeground(); setCopyable(true) }
    private val testResult = JBLabel().apply { setCopyable(true) }
    private var targets: List<FlyTarget> = emptyList()

    fun build(panel: Panel, dataSource: javax.swing.JComboBox<DataSource>) = with(panel) {
        val visible = object : ComponentPredicate() {
            override fun invoke() = dataSource.selectedItem == DataSource.FLY
            override fun addListener(listener: (Boolean) -> Unit) = dataSource.addActionListener { listener(invoke()) }
        }
        rowsRange {
            row("Fly executable:") {
                cell(pathField).bindText(s::flyPath).columns(COLUMNS_LARGE)
                    .comment(detectedComment())
            }
            row("Target:") {
                cell(targetBox).bindItem({ s.flyTarget.ifEmpty { null } }, { s.flyTarget = it.orEmpty() })
                link("Reload") { loadTargets() }
            }
            row("") { cell(targetInfo) }
            row("Team:") {
                cell(teamField).bindText(s::flyTeam).columns(COLUMNS_MEDIUM)
                    .comment("Leave empty to use the team the target was logged in with.")
            }
            row {
                button("Test Connection") { test() }
                cell(testResult)
            }
            row {
                comment(
                    "PipeDeck runs read-only fly commands against the target you choose. It never logs in, syncs or reads " +
                        "tokens. If your session expires, run <code>fly -t TARGET login</code> in a terminal.",
                )
            }
        }.visibleIf(visible)
        targetBox.renderer = com.intellij.ui.dsl.listCellRenderer.textListCellRenderer<String?> { it ?: "Choose a target" }
        targetBox.addActionListener { describeTarget() }
        loadTargets()
    }

    private fun detectedComment(): String = when (val r = FlyExecutable.resolve(null)) {
        is FlyExecutable.Resolution.Found -> "Leave empty to use the detected ${StringUtil.escapeXmlEntities(r.path.toString())}"
        is FlyExecutable.Resolution.NotFound -> "fly was not found on PATH; enter its absolute path."
    }

    private fun cli() = FlyCli(ProcessCommandRunner(maxConcurrent = 1)) { pathField.text }

    private fun background(work: suspend () -> Unit) {
        ApplicationManager.getApplication().executeOnPooledThread { runBlocking { work() } }
    }

    private fun ui(f: () -> Unit) = ApplicationManager.getApplication().invokeLater(f, ModalityState.any())

    private fun loadTargets() {
        targetInfo.text = "Reading fly targets…"
        background {
            val r = cli().targets()
            ui {
                val saved = (targetBox.selectedItem as? String) ?: s.flyTarget.ifEmpty { null }
                when (r) {
                    is FlyCall.Ok -> {
                        targets = r.value
                        // A saved target that no longer exists stays visible so the problem is explained, not hidden.
                        targetModel.replaceAll((r.value.map { it.name } + listOfNotNull(saved)).distinct())
                        targetBox.selectedItem = saved ?: r.value.singleOrNull()?.name
                        describeTarget()
                    }
                    is FlyCall.Failed -> {
                        targets = emptyList()
                        targetModel.replaceAll(listOfNotNull(saved))
                        targetBox.selectedItem = saved
                        targetInfo.text = r.failure.message
                    }
                }
            }
        }
    }

    private fun describeTarget() {
        val name = targetBox.selectedItem as? String
        val t = targets.firstOrNull { it.name == name }
        targetInfo.foreground = UIUtil.getContextHelpForeground()
        targetInfo.text = when {
            name == null -> if (targets.isEmpty()) "No saved targets. Create one with fly -t NAME login -c URL in a terminal." else ""
            t == null -> "\"$name\" is not in fly targets."
            else -> {
                val expiry = t.expiry?.let { e ->
                    val at = TIME.format(e.atZone(ZoneId.systemDefault()))
                    if (t.expired(Instant.now())) "session expired $at" else "session valid until $at"
                } ?: "session expiry unknown"
                "Team ${t.team} · ${FlyErrors.sanitize(t.url)} · $expiry"
            }
        }
        if (t?.expired(Instant.now()) == true) targetInfo.foreground = JBColor.RED
    }

    private fun test() {
        val target = (targetBox.selectedItem as? String).orEmpty()
        val team = teamField.text
        testResult.icon = com.intellij.ui.AnimatedIcon.Default.INSTANCE
        testResult.text = "Checking…"
        background {
            val r = FlyConnection(cli()).check(target, team)
            ui {
                testResult.icon = null
                testResult.text = when (r) {
                    is FlyCall.Ok -> "<html>Connected as <b>${esc(r.value.user.userName)}</b>, team <b>${esc(r.value.team)}</b>." +
                        " Your teams: ${esc(r.value.user.teams.keys.sorted().joinToString())}</html>"
                    is FlyCall.Failed -> "<html><b>${esc(r.failure.reason.title)}</b>: ${esc(r.failure.message)}" +
                        (r.failure.hint?.let { " Run <code>${esc(it)}</code> in a terminal." } ?: "") + "</html>"
                }
            }
        }
    }

    private fun esc(t: String) = StringUtil.escapeXmlEntities(t)

    private companion object {
        val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM HH:mm")
    }
}
