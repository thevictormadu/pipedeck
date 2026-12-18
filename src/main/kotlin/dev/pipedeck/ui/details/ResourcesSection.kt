package dev.pipedeck.ui.details

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.EDT
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.CollectionListModel
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.pipedeck.application.monitor.PipeDeckService
import dev.pipedeck.domain.model.*
import dev.pipedeck.domain.ports.CiCommand
import dev.pipedeck.domain.ports.PipelineCommand
import dev.pipedeck.ui.common.*
import dev.pipedeck.ui.toolwindow.PipeDeckNavigator
import kotlinx.coroutines.*
import java.awt.BorderLayout
import java.awt.datatransfer.StringSelection
import java.time.Instant
import javax.swing.JPanel

/**
 * The pipeline's resources with their last check and pin (decision 84): view a check's log, check now, pin or
 * unpin a version. Changes go through [run], which confirms first.
 */
internal class ResourcesSection(
    private val project: Project,
    private val key: PipelineKey,
    private val scope: CoroutineScope,
    private val run: (CiCommand) -> Unit,
    private val onLoaded: () -> Unit,
) {
    private val service = PipeDeckService.getInstance(project)

    /** Null until loaded. */
    var resources: List<ResourceSnapshot>? = null
        private set
    private var loadedAt: Instant? = null
    private var loading = false

    private val message = JBLabel().apply { foreground = UIUtil.getContextHelpForeground(); border = JBUI.Borders.empty(6, 12); isVisible = false }
    val list = RowList(CollectionListModel<ResourceSnapshot>(), ::describe, { it.name }, { openCheckLog(it) }, ::menu, onAction = ::onAction)
        .apply { accessibleContext.accessibleName = "Resources"; emptyText.loading("resources") }
    val component = JPanel(BorderLayout()).apply {
        add(message, BorderLayout.NORTH)
        add(JBScrollPane(list).apply { border = JBUI.Borders.empty() }, BorderLayout.CENTER)
    }

    /** Reloads when forced or when the last load is older than [maxAgeSeconds]. */
    fun load(force: Boolean = false, maxAgeSeconds: Long = 60) {
        if (loading) return
        val at = loadedAt
        if (!force && at != null && at.isAfter(Instant.now().minusSeconds(maxAgeSeconds))) return
        loading = true
        scope.launch {
            val r = try {
                service.provider.resources(key)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                CiResult.Failure(FailureReason.UNKNOWN, "")
            }
            withContext(Dispatchers.EDT) {
                loading = false
                loadedAt = Instant.now()
                when (r) {
                    is CiResult.Success -> show(r.data, null)
                    is CiResult.Partial -> show(r.data, r.warnings.joinToString(" "))
                    is CiResult.Failure -> {
                        list.emptyText.failed("resources") { load(force = true) }
                        message.text = "<html>${StringUtil.escapeXmlEntities(ListStates.failureMessage("resources", r.reason.title, r.message))}</html>"
                        message.isVisible = true
                    }
                }
                onLoaded()
            }
        }
    }

    private fun show(data: List<ResourceSnapshot>, warning: String?) {
        // Problems first, then by name, so a failing check is the first thing seen.
        val sorted = data.sortedWith(compareBy<ResourceSnapshot>({ it.check?.status?.isProblem != true }, { it.pinnedVersion == null }, { it.name }))
        resources = sorted
        list.replace(sorted) { it.name }
        list.emptyText.empty("This pipeline has no resources")
        message.text = warning.orEmpty()
        message.isVisible = !warning.isNullOrEmpty()
    }

    fun select(resource: String) {
        val i = list.model.items.indexOfFirst { it.name == resource }
        if (i >= 0) { list.selectedIndex = i; list.ensureIndexIsVisible(i) }
    }

    private fun describe(r: ResourceSnapshot): RowContent {
        val now = Instant.now()
        val check = r.check
        val checked = (check?.endedAt ?: r.lastChecked)?.let { "checked ${StatusUi.relative(it, now)}" } ?: "not checked yet"
        val badge = check?.let { statusBadge(it.status) }
        val tags = listOfNotNull(
            r.pinnedVersion?.let { Tag("pinned") },
        )
        val pin = r.pinnedVersion?.let { v -> "<br>Pinned to ${StringUtil.escapeXmlEntities(versionText(v))}" +
            (r.pinComment?.let { "<br>${StringUtil.escapeXmlEntities(it)}" } ?: "") +
            (if (r.pinnedInConfig) "<br>Pinned in the pipeline config" else "") }.orEmpty()
        return RowContent(
            title = r.name,
            accessibleName = "${r.name}, ${r.type}, ${check?.status?.label ?: "no check"}, $checked" + (if (r.pinnedVersion != null) ", pinned" else ""),
            bold = check?.status?.isProblem == true,
            tags = tags,
            badge = badge,
            detail = "${r.type}  ·  $checked",
            accent = if (check?.status?.isProblem == true) RowColors.failure else null,
            tooltip = "<html><b>${StringUtil.escapeXmlEntities(r.name)}</b> (${StringUtil.escapeXmlEntities(r.type)})<br>" +
                (check?.let { "Last check ${it.status.label.lowercase()}" + (it.endedAt?.let { t -> " at ${StatusUi.absolute(t)}" } ?: "") } ?: "No check build") +
                pin + "</html>",
            actions = listOfNotNull(
                RowAction(ACTION_CHECK, AllIcons.Actions.Refresh, "Check ${r.name} now…").takeIf { service.buildCommandsEnabled },
                r.checkBuildKey?.let { RowAction(ACTION_LOG, PipelineDetailPanel.LOGS_ICON, "View the log of the last check") },
            ),
        )
    }

    private fun onAction(r: ResourceSnapshot, id: String) {
        when (id) {
            ACTION_CHECK -> run(PipelineCommand.CheckResource(key, r.name))
            ACTION_LOG -> openCheckLog(r)
        }
    }

    private fun openCheckLog(r: ResourceSnapshot) {
        r.checkBuildKey?.let { PipeDeckNavigator.getInstance(project).openLogs(it) }
    }

    private fun menu(r: ResourceSnapshot): DefaultActionGroup = DefaultActionGroup().apply {
        r.checkBuildKey?.let { add(action("View Check Log", "Open the log of the last check of ${r.name}", PipelineDetailPanel.LOGS_ICON) { openCheckLog(r) }) }
        if (service.buildCommandsEnabled) {
            add(action("Check Now…", "Ask Concourse to look for new versions of ${r.name}", AllIcons.Actions.Refresh) {
                run(PipelineCommand.CheckResource(key, r.name))
            })
            add(action("Pin Version…", "Use only one version of ${r.name} until it is unpinned", AllIcons.General.Pin_tab) { choosePin(r) })
            if (r.pinnedVersion != null) add(action(
                "Unpin", if (r.pinnedInConfig) "Pinned in the pipeline config; change the config to unpin" else "Go back to using the newest versions",
                enabled = { !r.pinnedInConfig },
            ) { run(PipelineCommand.Unpin(key, r.name)) })
            addSeparator()
        }
        add(action("Copy Resource Name", null, AllIcons.Actions.Copy) { CopyPasteManager.getInstance().setContents(StringSelection(r.name)) })
        add(browserAction("Open Resource in Browser") { service.resourceUrl(key, r.name) })
    }

    /** Lists recent versions in a type-to-filter popup; picking one asks to pin it. */
    private fun choosePin(r: ResourceSnapshot) {
        scope.launch {
            val result = try {
                service.provider.versions(key, r.name, VERSION_LIMIT)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                CiResult.Failure(FailureReason.UNKNOWN, "")
            }
            withContext(Dispatchers.EDT) {
                val versions = when (result) {
                    is CiResult.Success -> result.data
                    is CiResult.Partial -> result.data
                    is CiResult.Failure -> return@withContext notify("Versions of ${r.name} could not be read", listOf(result.reason.title, result.message).filter { it.isNotBlank() }.joinToString(". "))
                }.filter { it.enabled && it.pinField != null }
                if (versions.isEmpty()) return@withContext notify("No version of ${r.name} can be pinned here", "Pin it in the Concourse web UI instead.")
                JBPopupFactory.getInstance().createPopupChooserBuilder(versions)
                    .setTitle("Pin ${r.name} to")
                    .setRenderer(object : com.intellij.ui.ColoredListCellRenderer<ResourceVersionInfo>() {
                        override fun customizeCellRenderer(l: javax.swing.JList<out ResourceVersionInfo>, v: ResourceVersionInfo?, i: Int, sel: Boolean, focus: Boolean) {
                            if (v == null) return
                            append(v.label)
                            versionDetail(v).takeIf { it.isNotEmpty() }?.let { append("  ·  $it", com.intellij.ui.SimpleTextAttributes.GRAYED_ATTRIBUTES) }
                            com.intellij.ui.speedSearch.SpeedSearchUtil.applySpeedSearchHighlighting(l, this, true, sel)
                        }
                    })
                    .setNamerForFiltering { versionRow(it) }
                    .setFilterAlwaysVisible(true)
                    .setItemChosenCallback { v ->
                        val (k, value) = v.pinField ?: return@setItemChosenCallback
                        run(PipelineCommand.Pin(key, r.name, k, value, v.label))
                    }
                    .createPopup()
                    .let { popup ->
                        val i = list.model.items.indexOf(r)
                        val cell = if (i >= 0) list.getCellBounds(i, i) else null
                        if (cell != null && list.isShowing) popup.show(RelativePoint(list, java.awt.Point(cell.x + JBUI.scale(24), cell.y + cell.height)))
                        else popup.showInFocusCenter()
                    }
            }
        }
    }

    private fun versionDetail(v: ResourceVersionInfo): String {
        val m = v.metadata
        return listOfNotNull(
            m["message"]?.lineSequence()?.firstOrNull()?.take(70),
            m["author"],
            m["author_date"] ?: m["committer_date"],
        ).filter { it.isNotBlank() }.joinToString("  ·  ")
    }

    private fun versionRow(v: ResourceVersionInfo) = listOf(v.label, versionDetail(v)).filter { it.isNotEmpty() }.joinToString("  ·  ")

    private fun versionText(v: Map<String, String>) = v["ref"]?.take(10) ?: v.entries.joinToString(", ") { "${it.key}: ${it.value}" }

    private fun notify(title: String, body: String) {
        com.intellij.notification.NotificationGroupManager.getInstance().getNotificationGroup("PipeDeck")
            .createNotification(title, StringUtil.escapeXmlEntities(body), com.intellij.notification.NotificationType.WARNING).notify(project)
    }

    companion object {
        const val VERSION_LIMIT = 30
        private const val ACTION_CHECK = "check"
        private const val ACTION_LOG = "log"
    }
}
