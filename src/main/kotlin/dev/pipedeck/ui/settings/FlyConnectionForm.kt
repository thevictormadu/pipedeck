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
 * Fly part of the Connection settings: executable, saved target and teams, plus an explicit, read-only
 * "Test Connection". Targets come from `fly targets` (local); nothing here logs in or edits ~/.flyrc.
 */
internal class FlyConnectionForm(private val s: AppSettings.State) {
    private val pathField = JBTextField()
    private val targetModel = CollectionComboBoxModel<String>()
    private val targetBox = ComboBox(targetModel)
    private val teamField = JBTextField()
    private lateinit var targetInfo: javax.swing.JEditorPane
    private lateinit var testResult: javax.swing.JEditorPane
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
                cell(targetBox).bindItem({ s.flyTarget.ifEmpty { null } }, { s.flyTarget = it.orEmpty() }).columns(COLUMNS_SHORT)
                link("Reload") { loadTargets() }
            }
            row("") { targetInfo = comment("", MAX_LINE_LENGTH_WORD_WRAP).component }
            row("Teams:") {
                cell(teamField).bindText(s::flyTeam).columns(COLUMNS_MEDIUM)
                    .comment("Comma separated. Leave empty to use the team the target was logged in with.")
                link("Choose…") { chooseTeams() }
            }
            row { button("Test Connection") { test() } }
            // Own row with word wrap: a long result must never widen the settings page.
            row { testResult = text("", MAX_LINE_LENGTH_WORD_WRAP).align(AlignX.FILL).component }
            row {
                comment(
                    maxLineLength = MAX_LINE_LENGTH_WORD_WRAP,
                    comment = "PipeDeck runs read-only fly commands against the target you choose. It never logs in, syncs or reads " +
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
                        targetInfo.text = esc(r.failure.message)
                    }
                }
            }
        }
    }

    private fun describeTarget() {
        val name = targetBox.selectedItem as? String
        val t = targets.firstOrNull { it.name == name }
        targetInfo.text = when {
            name == null -> if (targets.isEmpty()) "No saved targets. Create one with <code>fly -t NAME login -c URL</code> in a terminal." else "Choose a target to see its team and session expiry."
            t == null -> esc("\"$name\" is not in fly targets.")
            else -> {
                val expiry = t.expiry?.let { e ->
                    val at = TIME.format(e.atZone(ZoneId.systemDefault()))
                    if (t.expired(Instant.now())) "session expired $at" else "session valid until $at"
                } ?: "session expiry unknown"
                val line = esc("Team ${t.team} · ${FlyErrors.sanitize(t.url)} · $expiry")
                if (t.expired(Instant.now())) "$line. Run <code>${esc("fly -t ${t.name} login")}</code> in a terminal." else line
            }
        }
    }

    /** Lists the user's teams (read-only `fly userinfo`) as checkboxes; the field stays editable by hand. */
    private fun chooseTeams() {
        val target = (targetBox.selectedItem as? String).orEmpty()
        if (target.isEmpty()) { testResult.text = "Choose a target first."; return }
        testResult.text = "Reading your teams…"
        background {
            val r = cli().userinfo(target)
            ui {
                when (r) {
                    is FlyCall.Failed -> testResult.text = "<b>${esc(r.failure.reason.title)}</b>: ${esc(r.failure.message)}" +
                        (r.failure.hint?.let { " Run <code>${esc(it)}</code> in a terminal." } ?: "")
                    is FlyCall.Ok -> {
                        testResult.text = ""
                        val own = targets.firstOrNull { it.name == target }?.team
                        val current = parseTeams(teamField.text).ifEmpty { listOfNotNull(own) }
                        val all = (r.value.teams.keys + current).distinct().sortedBy { it.lowercase() }
                        val list = com.intellij.ui.CheckBoxList<String>().apply { all.forEach { addItem(it, it, it in current) } }
                        val dialog = object : com.intellij.openapi.ui.DialogWrapper(teamField, false) {
                            init { title = "Teams to Monitor"; init() }
                            override fun createCenterPanel() = com.intellij.ui.components.JBScrollPane(list).apply {
                                preferredSize = java.awt.Dimension(com.intellij.util.ui.JBUI.scale(280), com.intellij.util.ui.JBUI.scale(240))
                            }
                        }
                        if (dialog.showAndGet()) {
                            val chosen = all.filter { list.isItemSelected(it) }
                            teamField.text = if (chosen == listOfNotNull(own)) "" else chosen.joinToString(", ")
                        }
                    }
                }
            }
        }
    }

    private fun test() {
        val target = (targetBox.selectedItem as? String).orEmpty()
        val team = teamField.text
        testResult.text = "Checking…"
        background {
            val r = FlyConnection(cli()).check(target, team)
            ui {
                testResult.text = when (r) {
                    is FlyCall.Ok -> "Connected as <b>${esc(r.value.user.userName)}</b>, ${if (r.value.teams.size == 1) "team" else "teams"} <b>${esc(r.value.teams.joinToString())}</b>." +
                        " Your teams: ${esc(r.value.user.teams.keys.sorted().joinToString())}."
                    is FlyCall.Failed -> "<b>${esc(r.failure.reason.title)}</b>: ${esc(r.failure.message)}" +
                        (r.failure.hint?.let { " Run <code>${esc(it)}</code> in a terminal." } ?: "")
                }
            }
        }
    }

    private fun esc(t: String) = StringUtil.escapeXmlEntities(t)

    private companion object {
        val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM HH:mm")
    }
}
