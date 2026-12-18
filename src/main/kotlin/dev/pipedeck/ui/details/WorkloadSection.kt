package dev.pipedeck.ui.details

import dev.pipedeck.ui.terminal.KubeTerminal
import dev.pipedeck.application.workload.KubeTerminalCommands
import dev.pipedeck.application.workload.EventScope
import dev.pipedeck.application.workload.PodInfo
import dev.pipedeck.ui.editor.KubeEditorOpener
import dev.pipedeck.ui.editor.KubeLogFile
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.InplaceButton
import com.intellij.ui.JBColor
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.pipedeck.application.monitor.PipeDeckService
import dev.pipedeck.application.presentation.PipelinePresentation
import dev.pipedeck.application.workload.WorkloadBinding
import dev.pipedeck.application.workload.WorkloadHealth
import dev.pipedeck.application.workload.WorkloadSuggest
import dev.pipedeck.domain.model.BuildStatus
import java.time.Instant
import dev.pipedeck.domain.model.PipelineKey
import dev.pipedeck.ui.common.action
import dev.pipedeck.ui.common.smallFont
import dev.pipedeck.ui.common.StatusUi
import dev.pipedeck.ui.common.WrappingText
import java.awt.BorderLayout
import java.awt.datatransfer.StringSelection
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.swing.BoxLayout
import javax.swing.JPanel

/**
 * RUNTIME section of a pipeline detail tab: the Kubernetes workloads the user linked to this pipeline, with their live
 * read-only status (PD-062/063). Hidden unless Kubernetes is enabled. Status is fetched only while the tab is showing,
 * at most every [WorkloadMonitor.POLL_INTERVAL], plus on Refresh.
 */
internal class WorkloadSection(private val project: Project, private val key: PipelineKey, private val jobs: () -> List<String>) {
    private val service = PipeDeckService.getInstance(project)
    private val group = PipelinePresentation.pipelineGroupKey(key)
    private val rows = JPanel(com.intellij.ui.components.panels.VerticalLayout(0)).apply { isOpaque = false }
    private var shown: Any? = null
    private var allSuggestions = false
    private var ticks = 0
    /** Pod lists the user toggled; otherwise pods are open unless the workload is Ready. */
    private val podsToggled = HashMap<String, Boolean>()
    /** Cards the user expanded in this tab; every card starts collapsed (owner). */
    private val expandedCards = HashSet<String>()

    /** The kubectl context, shown once here when every link uses the same one. */
    private val contextLabel = JBLabel().apply { font = smallFont(); foreground = UIUtil.getContextHelpForeground(); border = JBUI.Borders.emptyLeft(8) }
    private var sharedContext: String? = null
    private var sharedName: String? = null

    val component = JPanel(BorderLayout()).apply {
        border = JBUI.Borders.empty(6, 12, 8, 8)
        val head = JPanel(BorderLayout()).apply {
            isOpaque = false
            add(JBLabel("RUNTIME").apply { font = smallFont().deriveFont(java.awt.Font.BOLD); foreground = UIUtil.getContextHelpForeground() }, BorderLayout.WEST)
            add(ActionLink("Link Workload…") { openDialog(null) }.apply { toolTipText = "Link the Helm release or Deployment that this pipeline deploys (read-only)" }, BorderLayout.EAST)
        }
        head.add(contextLabel, BorderLayout.CENTER)
        add(head, BorderLayout.NORTH)
        add(rows, BorderLayout.CENTER)
    }

    /** Problems first (Degraded, Progressing, not read yet), then Ready, then Scaled down; by environment within each. */
    private fun bindings() = service.workloadBindings(group).sortedWith(compareBy({ healthRank(health(it)) }, { it.environment.lowercase() }, { it.name }))

    private fun health(b: WorkloadBinding): WorkloadHealth? =
        if (b.isRelease) service.workloads.release(b.id)?.takeIf { it.binding == b }?.health
        else service.workloads.snapshot(b.id)?.takeIf { it.binding == b }?.health

    private fun healthRank(h: WorkloadHealth?) = when (h) {
        WorkloadHealth.DEGRADED -> 0
        WorkloadHealth.PROGRESSING -> 1
        WorkloadHealth.UNKNOWN, null -> 2
        WorkloadHealth.READY -> 3
        WorkloadHealth.SCALED_DOWN -> 4
    }

    /** Snapshot without its observation time, so a poll that changed nothing does not rebuild the cards. */
    private fun content(b: WorkloadBinding): Any? =
        if (b.isRelease) service.workloads.release(b.id)?.let { r -> r.copy(observedAt = Instant.EPOCH, deployments = r.deployments.map { it.copy(observedAt = Instant.EPOCH) }) }
        else service.workloads.snapshot(b.id)?.copy(observedAt = Instant.EPOCH)

    private fun observedAt(id: String): Instant? {
        val parent = id.substringBefore('/')
        val release = service.workloads.release(parent)
        return when {
            id != parent -> release?.deployments?.firstOrNull { it.binding.id == id }?.observedAt
            release != null -> release.observedAt
            else -> service.workloads.snapshot(id)?.observedAt
        }
    }

    /** Updates the "observed … ago" labels in place (no rebuild, so hover, tooltips and menus are undisturbed). */
    private fun updateAges(c: java.awt.Container, now: Instant) {
        for (child in c.components) {
            val id = (child as? JBLabel)?.getClientProperty(WorkloadCard.OBSERVED) as? String
            if (id != null) observedAt(id)?.let { child.text = StatusUi.relative(it, now) }
            if (child is java.awt.Container) updateAges(child, now)
        }
    }

    /** Called by the panel's ticker: polls while visible and monitoring runs, and keeps ages current. */
    fun tick() {
        if (!component.isShowing || !service.kubernetesEnabled) return
        // Paused monitoring stops automatic reads; the card's Refresh still works.
        if (!service.state.monitoringPaused) bindings().forEach { service.requestWorkload(it) }
        updateAges(rows, Instant.now())
        // Pod ages and the like change by the minute: rebuild once a minute, but not while the pointer is over the cards.
        if (++ticks % 12 == 0 && component.getMousePosition(true) == null) { shown = null; refresh() }
    }

    fun refresh() {
        component.isVisible = service.kubernetesEnabled
        if (!component.isVisible) return
        val bindings = bindings()
        val now = Instant.now()
        // Listing Deployments for suggestions runs kubectl, so only while the tab is visible.
        val suggestions = if (component.isShowing) service.workloadSuggestions(key) else null
        val state = bindings.map { b -> Triple(b, content(b), service.workloads.loading(b.id)) } to ciKey(bindings) to podsToggled.toMap() to expandedCards.toSet() to suggestions
        if (state == shown) return
        shown = state
        rows.removeAll()
        if (bindings.isEmpty()) {
            rows.add(WrappingText.row(null, "No workloads linked. Link the Helm release (or Deployment) this pipeline deploys to see its health, pods, logs, events and Helm tests here, next to the builds. PipeDeck only reads from the cluster (kubectl get).",
                UIUtil.getLabelFont(), UIUtil.getContextHelpForeground()).apply { border = JBUI.Borders.emptyTop(4) })
        }
        sharedContext = bindings.map { it.context }.distinct().singleOrNull()
        // Several environments of one service: name it once here and let the cards show only the environment.
        sharedName = bindings.map { it.name }.distinct().singleOrNull()?.takeIf { bindings.size > 1 }
        contextLabel.text = listOfNotNull(sharedName, sharedContext).joinToString("  ·  ", prefix = if (sharedName != null || sharedContext != null) "·  " else "")
        contextLabel.toolTipText = listOfNotNull(sharedName?.let { "Every linked workload is named $it" }, sharedContext?.let { "Kubernetes context of every linked workload: $it" })
            .joinToString("<br>").ifEmpty { null }?.let { "<html>$it</html>" }
        suggestions?.let { addSuggestions(it, bindings.isEmpty()) }
        // Collapsed cards share rows (up to three columns as width allows); an expanded card takes a whole row.
        val grid = CardGrid()
        for (b in bindings) {
            val wide = b.id in expandedCards
            if (b.isRelease) { grid.add(releaseCard(b, now), wide); continue }
            val snap = service.workloads.snapshot(b.id)?.takeIf { it.binding == b }
            if (snap == null && component.isShowing) service.requestWorkload(b)
            grid.add(deploymentCard(b, b, snap, now), wide)
        }
        if (bindings.isNotEmpty()) {
            // A thin line separates the suggestions from the cards.
            if (rows.componentCount > 0) rows.add(JPanel().apply {
                isOpaque = false
                border = JBUI.Borders.compound(JBUI.Borders.emptyTop(6), JBUI.Borders.customLineTop(com.intellij.ui.JBColor.border()))
                preferredSize = JBUI.size(0, 7)
            })
            rows.add(grid)
        }
        rows.revalidate(); rows.repaint()
    }

    private fun releaseCard(b: WorkloadBinding, now: Instant): javax.swing.JComponent {
        val rel = service.workloads.release(b.id)?.takeIf { it.binding == b }
        if (rel == null && component.isShowing) service.requestWorkload(b)
        val stubs = "${b.id}#stubs"
        return ReleaseCard.build(b, rel, service.workloads.loading(b.id), now, ReleaseCard.Actions(
            refresh = { service.requestWorkload(b, force = true) },
            more = { c -> menu(b, c) },
            expanded = b.id in expandedCards,
            toggleExpanded = { if (!expandedCards.remove(b.id)) expandedCards += b.id; refresh() },
            stubsExpanded = stubs in expandedCards,
            toggleStubs = { if (!expandedCards.remove(stubs)) expandedCards += stubs; refresh() },
            watched = service.isWorkloadWatched(b.id),
            toggleWatched = { service.setWorkloadWatched(b, !service.isWorkloadWatched(b.id)); shown = null; refresh() },
            deployment = { s -> deploymentCard(s.binding, b, s, now).apply { border = JBUI.Borders.emptyTop(2) } },
            testLogs = { p -> KubeEditorOpener.openLogs(project, b, key, p, mainContainer(b, p), previous = false) },
            testEvents = { p -> KubeEditorOpener.openEvents(project, EventScope.Pod(b, p.name, p.uid), key) },
            place = place(b),
            showName = sharedName == null,
        ))
    }

    /** A Deployment card: a Deployment link ([link] == [b]) or one Deployment of the release [link]. */
    private fun deploymentCard(b: WorkloadBinding, link: WorkloadBinding, snap: dev.pipedeck.application.workload.WorkloadSnapshot?, now: Instant): javax.swing.JComponent {
        val expanded = podsToggled[b.id] ?: (snap?.health != WorkloadHealth.READY)
        return WorkloadCard.build(b, snap, service.workloads.loading(b.id), ci(b), expanded, now, WorkloadCard.Actions(
            refresh = { service.requestWorkload(link, force = true) },
            more = { c -> menu(b, c, link) },
            togglePods = { podsToggled[b.id] = !expanded; refresh() },
            copy = { CopyPasteManager.getInstance().setContents(StringSelection(it)) },
            pod = { p, c -> podMenu(b, p, c) },
            events = { KubeEditorOpener.openEvents(project, EventScope.Deployment(b), key) },
            watched = service.isWorkloadWatched(link.id),
            toggleWatched = { service.setWorkloadWatched(link, !service.isWorkloadWatched(link.id)); shown = null; refresh() },
            configMap = { ref -> dev.pipedeck.ui.editor.KubeConfigMapOpener.open(project, b, ref.name, ref.usages, ref.secret) },
            expanded = b.id in expandedCards,
            toggleExpanded = { if (!expandedCards.remove(b.id)) expandedCards += b.id; refresh() },
            allLogs = { allLogs(b) },
            terminal = if (KubeTerminal.available()) ({ deploymentTerminal(b) }) else null,
            podTerminal = if (KubeTerminal.available()) ({ p -> podTerminal(b, p, mainContainer(b, p)) }) else null,
            place = if (link.isRelease) null else place(b),
            showName = link.isRelease || sharedName == null,
        ))
    }

    /** Namespace, plus the context unless the section header already shows it. */
    private fun place(b: WorkloadBinding) = if (sharedContext == b.context) b.namespace else "${b.namespace} · ${b.context}"

    private fun addSuggestions(s: PipeDeckService.WorkloadSuggestions, nothingLinked: Boolean) {
        val labelFont = UIUtil.getLabelFont()
        val hint = UIUtil.getContextHelpForeground()
        s.suggestions.take(if (allSuggestions) Int.MAX_VALUE else MAX_SUGGESTIONS).forEach { sg ->
            val text = WrappingText.row(AllIcons.Actions.IntentionBulb,
                "Suggested: ${sg.label} in ${sg.namespace} (${(sg.reasons + listOfNotNull("namespace found under the same parent; linking adds it to your list".takeIf { sg.discovered })).joinToString("; ")})",
                labelFont, UIUtil.getLabelForeground())
            val links = JPanel(com.intellij.ui.components.panels.HorizontalLayout(JBUI.scale(12))).apply {
                isOpaque = false; border = JBUI.Borders.emptyLeft(JBUI.scale(20))
                add(ActionLink("Link…") { openDialog(null, sg) }.apply { toolTipText = "Opens the link dialog prefilled; verify and save to link" })
                add(ActionLink("Not this one") { service.dismissWorkloadSuggestion(key, sg.id); shown = null; refresh() }.apply { font = smallFont() })
            }
            rows.add(JPanel(com.intellij.ui.components.panels.VerticalLayout(JBUI.scale(2))).apply {
                isOpaque = false; border = JBUI.Borders.emptyTop(6); add(text); add(links)
            })
        }
        val more = s.suggestions.size - MAX_SUGGESTIONS
        if (more > 0) {
            val toggle = ActionLink(if (allSuggestions) "Show fewer" else "Show $more more") { allSuggestions = !allSuggestions; shown = null; refresh() }
            rows.add(JPanel(com.intellij.ui.components.panels.HorizontalLayout(0)).apply {
                isOpaque = false; border = JBUI.Borders.empty(6, JBUI.scale(20), 0, 0); add(toggle)
            })
        }
        if (!nothingLinked && s.suggestions.isEmpty()) return
        val where = if (s.discoveredCount > 0) "your ${s.namespaces.size} namespace${if (s.namespaces.size == 1) "" else "s"} and ${s.discoveredCount} found under the same parent"
            else s.namespaces.joinToString()
        val note = when {
            s.suggestions.isNotEmpty() -> null
            s.loading -> "Looking for Deployments starting with \"${WorkloadSuggest.prefix(key.name)}\" in $where…"
            s.failures.size == s.namespaces.size -> "Could not look for matching Deployments: " +
                s.failures.entries.joinToString("; ") { (ns, f) -> "$ns: ${f.kind.title.lowercase()}" }
            else -> "No Deployment starting with \"${WorkloadSuggest.prefix(key.name)}\" in $where" +
                (s.failures.takeIf { it.isNotEmpty() }?.let { f -> " (not readable: ${f.keys.joinToString()})" } ?: "") +
                ". Add namespaces in Settings › PipeDeck › Kubernetes."
        }
        note?.let { rows.add(WrappingText.row(null, it, smallFont(), hint).apply { border = JBUI.Borders.emptyTop(4) }) }
    }

    /** CI side of the CI-vs-runtime comparison: the linked deploy job's last completed build, else the pipeline's status. */
    private fun ci(b: WorkloadBinding): BuildStatus? {
        val view = service.view(key) ?: return null
        if (b.job != null) return view.snapshot.jobs.firstOrNull { it.key.name == b.job }?.lastCompleted?.status
        return view.summary.primary
    }

    private fun ciKey(bindings: List<WorkloadBinding>) = bindings.map { ci(it) }

    private fun allLogs(b: WorkloadBinding) =
        KubeEditorOpener.openDeploymentLogs(project, b, key, service.workloads.snapshot(b.id)?.takeIf { it.binding == b })

    private val kubectlPath get() = dev.pipedeck.application.settings.AppSettings.getInstance().state.kubectlPath

    private fun deploymentTerminal(b: WorkloadBinding) =
        KubeTerminal.open(project, "kubectl · ${b.name}", KubeTerminalCommands.deployment(kubectlPath, b))

    private fun podTerminal(b: WorkloadBinding, p: PodInfo, container: String) =
        KubeTerminal.open(project, "${p.name} · $container", KubeTerminalCommands.exec(kubectlPath, b, p.name, container))

    /** The linked container if the pod has it, else the first app container. */
    private fun mainContainer(b: WorkloadBinding, p: PodInfo) =
        p.app.firstOrNull { it.name == b.container }?.name ?: p.app.firstOrNull()?.name ?: b.container ?: b.name

    private fun menu(b: WorkloadBinding, c: java.awt.Component, link: WorkloadBinding = b) {
        val menu = DefaultActionGroup().apply {
            if (b.isRelease) {
                val watched = service.isWorkloadWatched(b.id)
                add(action(if (watched) "Stop Health Notifications" else "Notify on Health Changes",
                    "Balloon when a running Deployment of this release becomes degraded, unreadable or not found, and when it recovers", if (watched) StatusUi.bellFilled else StatusUi.bell) {
                    service.setWorkloadWatched(b, !watched); shown = null; refresh()
                })
                addSeparator()
                add(action("Edit Link…", null, AllIcons.Actions.Edit) { openDialog(b) })
                add(action("Copy kubectl Command", "A read-only command for this release, to run yourself", AllIcons.Actions.Copy) {
                    CopyPasteManager.getInstance().setContents(StringSelection("kubectl --context ${b.context} -n ${b.namespace} get deploy,pods -l ${b.releaseSelector}"))
                })
                addSeparator()
                add(action("Remove Link", null, AllIcons.General.Remove) { remove(b) })
                ActionManager.getInstance().createActionPopupMenu("PipeDeckWorkload", this).component.show(c, 0, c.height)
                return
            }
            add(action("Logs of All Pods", "Main container of every pod, merged and prefixed by pod, live", dev.pipedeck.ui.details.PipelineDetailPanel.LOGS_ICON) { allLogs(b) })
            if (KubeTerminal.available()) add(action("Open in Terminal", "A Terminal tab with kubectl get for this Deployment typed in; you press Enter", WorkloadCard.TERMINAL_ICON) { deploymentTerminal(b) })
            add(action("Deployment Events", "Recent events for the Deployment, its ReplicaSets and pods", AllIcons.General.Information) {
                KubeEditorOpener.openEvents(project, EventScope.Deployment(b), key)
            })
            val watched = service.isWorkloadWatched(link.id)
            add(action(if (watched) "Stop Health Notifications" else "Notify on Health Changes",
                "Balloon when this workload becomes degraded, unreadable or not found, and when it recovers", if (watched) StatusUi.bellFilled else StatusUi.bell) {
                service.setWorkloadWatched(link, !watched); shown = null; refresh()
            })
            addSeparator()
            add(action("Edit Link…", null, AllIcons.Actions.Edit) { openDialog(link) })
            add(action("Copy kubectl Command", "A read-only command for this workload, to run yourself", AllIcons.Actions.Copy) {
                CopyPasteManager.getInstance().setContents(StringSelection("kubectl --context ${b.context} -n ${b.namespace} get deployment ${b.name}"))
            })
            addSeparator()
            add(action("Remove Link", null, AllIcons.General.Remove) { remove(link) })
        }
        ActionManager.getInstance().createActionPopupMenu("PipeDeckWorkload", menu).component.show(c, 0, c.height)
    }

    /** Logs per container (the link's default container first), previous logs, and pod events. */
    private fun podMenu(b: WorkloadBinding, p: PodInfo, c: java.awt.Component) {
        val containers = p.app.sortedBy { if (it.name == b.container) 0 else 1 }
        val group = DefaultActionGroup().apply {
            for (ct in containers) {
                val suffix = if (containers.size > 1) " · ${ct.name}" else ""
                add(action("Logs$suffix", "Last ${KubeLogFile.TAIL} lines, then live, in the editor", dev.pipedeck.ui.details.PipelineDetailPanel.LOGS_ICON) {
                    KubeEditorOpener.openLogs(project, b, key, p, ct.name, previous = false)
                })
                add(action("Previous Logs$suffix", "The container instance before its last restart" +
                    if (ct.restarts == 0) " (no restarts recorded)" else "", AllIcons.Vcs.History) {
                    KubeEditorOpener.openLogs(project, b, key, p, ct.name, previous = true)
                })
            }
            addSeparator()
            add(action("Pod Events", "Recent events for this pod only", AllIcons.General.Information) {
                KubeEditorOpener.openEvents(project, EventScope.Pod(b, p.name, p.uid), key)
            })
            if (KubeTerminal.available()) {
                addSeparator()
                for (ct in containers) {
                    val suffix = if (containers.size > 1) " · ${ct.name}" else ""
                    add(action("Shell in Terminal$suffix", "A Terminal tab with kubectl exec … -- sh typed in; you press Enter", WorkloadCard.TERMINAL_ICON) { podTerminal(b, p, ct.name) })
                }
            }
            add(action("Copy Pod Name", null, AllIcons.Actions.Copy) { CopyPasteManager.getInstance().setContents(StringSelection(p.name)) })
        }
        ActionManager.getInstance().createActionPopupMenu("PipeDeckWorkload", group).component.show(c, 0, c.height)
    }

    private fun openDialog(existing: WorkloadBinding?, suggestion: dev.pipedeck.application.workload.WorkloadSuggestion? = null) {
        WorkloadLinkDialog(project, group, key.name, jobs(), existing, suggestion).show()
        shown = null
        refresh()
    }

    private fun remove(b: WorkloadBinding) {
        val ok = Messages.showYesNoDialog(
            project, "Remove the link to ${if (b.isRelease) "Helm release " else ""}${b.name} (${b.environment})? Nothing changes in the cluster.", "Remove Workload Link",
            "Remove", "Cancel", Messages.getQuestionIcon(),
        ) == Messages.YES
        if (ok) { service.removeWorkloadBinding(b.id); refresh() }
    }

    private companion object {
        const val MAX_SUGGESTIONS = 5
    }
}
