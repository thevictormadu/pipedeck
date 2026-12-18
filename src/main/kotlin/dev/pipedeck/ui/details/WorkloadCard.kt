package dev.pipedeck.ui.details

import com.intellij.icons.AllIcons
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.JBColor
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.ui.components.panels.HorizontalLayout
import com.intellij.ui.components.panels.VerticalLayout
import dev.pipedeck.application.workload.*
import dev.pipedeck.domain.model.BuildStatus
import dev.pipedeck.infrastructure.kube.KubeAccess
import dev.pipedeck.infrastructure.kube.KubeFailure
import dev.pipedeck.infrastructure.kube.KubeResource
import dev.pipedeck.ui.common.Badge
import dev.pipedeck.ui.common.BadgeComponent
import dev.pipedeck.ui.common.RowColors
import dev.pipedeck.ui.common.StatusUi
import dev.pipedeck.ui.common.WrappingText
import dev.pipedeck.ui.common.MiddleText
import dev.pipedeck.ui.common.smallFont
import java.awt.BorderLayout
import java.awt.Component
import java.time.Instant
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * One linked workload in the RUNTIME section (PD-063): runtime status pill, rollout summary, CI-vs-runtime notice,
 * conditions, unavailable reads, and current/old pods. Pure rendering from a [WorkloadSnapshot]; no IO.
 */
internal object WorkloadCard {
    class Actions(
        val refresh: () -> Unit,
        val more: (Component) -> Unit,
        val togglePods: () -> Unit,
        val copy: (String) -> Unit,
        /** Click on a pod row: offer its logs and events. */
        val pod: (PodInfo, Component) -> Unit = { _, _ -> },
        val events: () -> Unit = {},
        /** Health notifications for this link (PD-066): current state and toggle. */
        val watched: Boolean = false,
        val toggleWatched: () -> Unit = {},
        /** Open a referenced ConfigMap in a read-only editor tab. */
        val configMap: (ConfigMapRef) -> Unit = {},
        /** Collapsed cards show only the header, the summary line and warnings. */
        val expanded: Boolean = true,
        val toggleExpanded: () -> Unit = {},
        /** Merged live logs of every pod's main container. */
        val allLogs: () -> Unit = {},
        /** The pods editor tab of this Deployment (decision 99). */
        val podsTable: (() -> Unit)? = null,
        /** Terminal tab with a kubectl command typed in (decision 75); null when the Terminal plugin is unavailable. */
        val terminal: (() -> Unit)? = null,
        val podTerminal: ((PodInfo) -> Unit)? = null,
        /** Where it runs, as shown under the title; null when the section already says it (e.g. inside a release). */
        val place: String? = null,
        /** False when the section header already names every workload (they all share one name). */
        val showName: Boolean = true,
        /** False in the RUNTIME details column: always open, no chevron. */
        val collapsible: Boolean = true,
    )

    val TERMINAL_ICON: Icon get() = AllIcons.Nodes.Console

    fun build(
        binding: WorkloadBinding,
        snapshot: WorkloadSnapshot?,
        loading: Boolean,
        ci: BuildStatus?,
        podsExpanded: Boolean,
        now: Instant,
        actions: Actions,
    ): JComponent {
        val card = JPanel(VerticalLayout(0)).apply {
            isOpaque = false
            alignmentX = 0f
            border = JBUI.Borders.empty(6, 0, 4, 0)
        }
        card.add(header(binding, snapshot, loading, now, actions))
        // Everything under the header lines up with the pill, after the chevron.
        val body = JPanel(VerticalLayout(0)).apply { isOpaque = false; alignmentX = 0f; border = JBUI.Borders.emptyLeft(CHEVRON_INDENT) }
        card.add(body)
        val d = snapshot?.deployment
        val status = snapshot?.let { WorkloadRules.summary(it) } ?: if (loading) "Reading status…" else "Not observed yet"
        if (!actions.expanded) {
            body.add(muted(listOfNotNull(status, d?.revision?.let { "revision $it" }, actions.place, binding.job?.let { "job $it" }).joinToString("  ·  ")))
            if (snapshot != null) notices(snapshot, ci, actions, collapsed = true).forEach { body.add(it) }
            return card
        }
        body.add(facts(binding, snapshot, status, actions))
        if (snapshot != null) notices(snapshot, ci, actions, collapsed = false).forEach { body.add(it) }
        if (snapshot?.pods != null) pods(snapshot, now, actions).forEach { body.add(it) }
        if (d != null) sections(snapshot, now, actions).forEach { body.add(it) }
        return card
    }

    /** Left inset of the lines under the header, so they align with the pill after the chevron. */
    private val CHEVRON_INDENT get() = JBUI.scale(22)

    fun badge(h: WorkloadHealth): Badge = when (h) {
        WorkloadHealth.READY -> Badge(h.label, StatusUi.icon(BuildStatus.SUCCEEDED), RowColors.success)
        WorkloadHealth.PROGRESSING -> Badge(h.label, StatusUi.icon(BuildStatus.RUNNING), RowColors.running)
        WorkloadHealth.DEGRADED -> Badge(h.label, AllIcons.General.Error, RowColors.failure)
        WorkloadHealth.SCALED_DOWN -> Badge(h.label, StatusUi.icon(BuildStatus.PENDING), RowColors.pending)
        WorkloadHealth.UNKNOWN -> Badge(h.label, StatusUi.icon(BuildStatus.UNKNOWN), RowColors.neutral)
    }

    private fun header(b: WorkloadBinding, s: WorkloadSnapshot?, loading: Boolean, now: Instant, actions: Actions): JPanel {
        val health = s?.health ?: WorkloadHealth.UNKNOWN
        val pill = BadgeComponent().apply { update(badge(health), false, false) }
        val chevron = icon(if (actions.expanded) AllIcons.General.ArrowDown else AllIcons.General.ArrowRight,
            if (actions.expanded) "Collapse" else "Expand") { actions.toggleExpanded() }
        val auto = b.provenance == WorkloadBinding.PROVENANCE_AUTO
        val name = title(b.environment, b.name.takeIf { actions.showName }, "auto".takeIf { auto },
            if (auto) "Linked automatically: a Deployment with exactly this pipeline's name in one of your namespaces. Remove it from the ⋮ menu if it is wrong." else null)
        val west = JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
            isOpaque = false; add(if (actions.collapsible) flow(chevron, pill) else flow(pill), BorderLayout.WEST); add(name, BorderLayout.CENTER)
        }
        // The whole title (not just the chevron) toggles, like a tree node.
        val toggle = object : java.awt.event.MouseAdapter() {
            override fun mouseClicked(e: java.awt.event.MouseEvent) { if (e.button == java.awt.event.MouseEvent.BUTTON1) actions.toggleExpanded() }
        }
        if (actions.collapsible) for (c in listOf(west, pill, name) + name.components) { c.addMouseListener(toggle); c.cursor = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR) }
        val observed = when {
            loading -> JBLabel(AnimatedIcon.Default.INSTANCE).apply { toolTipText = "Reading from the cluster…" }
            s != null -> JBLabel(StatusUi.relative(s.observedAt, now)).apply {
                font = smallFont(); foreground = UIUtil.getContextHelpForeground(); putClientProperty(OBSERVED, b.id)
                toolTipText = "Observed ${StatusUi.absolute(s.observedAt)} (read-only kubectl get)"
            }
            else -> null
        }
        val east = flow(*listOfNotNull<JComponent>(
            observed,
            icon(if (actions.watched) StatusUi.bellFilled else StatusUi.bell,
                if (actions.watched) "Health notifications on: click to stop" else "Notify me when this workload's health changes (reads it every minute)") { actions.toggleWatched() },
            icon(PipelineDetailPanel.LOGS_ICON, "Logs of all pods (main container, live, prefixed by pod)") { actions.allLogs() },
            actions.terminal?.let { t -> icon(TERMINAL_ICON, "Open a Terminal tab with kubectl for this Deployment typed in (you press Enter)") { t() } },
            icon(AllIcons.Actions.Refresh, "Refresh now (read-only)") { actions.refresh() },
            icon(AllIcons.Actions.More, "More actions") { actions.more(it) },
        ).toTypedArray())
        return JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            isOpaque = false; alignmentX = 0f
            add(west, BorderLayout.CENTER)
            add(east, BorderLayout.EAST)
            toolTipText = "<html>Deployment <b>${esc(b.name)}</b><br>Context ${esc(b.context)}<br>Namespace ${esc(b.namespace)}" +
                (b.container?.let { "<br>Default container ${esc(it)}" } ?: "") +
                (b.verifiedAt?.let { "<br>Linked and verified ${StatusUi.absolute(it)}" } ?: "") + "</html>"
        }
    }

    /** Label/value pairs under the header: status, revision, images, where it runs, the deploy job. */
    private fun facts(b: WorkloadBinding, s: WorkloadSnapshot?, status: String, actions: Actions): JComponent {
        val rows = mutableListOf<Pair<String, JComponent>>()
        val d = s?.deployment
        val ready = s?.health == WorkloadHealth.READY
        rows += "Status" to value(status, color = if (s?.health == WorkloadHealth.DEGRADED) RowColors.failure else null,
            tooltip = if (ready) "Observed ready; not verified to be running a particular build (no digest or revision evidence from CI)." else null)
        d?.revision?.let { rows += "Revision" to value(it) }
        if (s != null) {
            val digests = WorkloadRules.digests(s)
            d?.images?.forEach { (container, image) ->
                val ds = digests[container].orEmpty()
                val text = image.substringAfterLast('/') + when (ds.size) { 0, 1 -> ""; else -> "  ·  ${ds.size} different digests running" }
                val label = if ((d.images.size) > 1) "Image ($container)" else "Image"
                rows += label to value(text, tooltip = "<html>${esc(image)}${ds.joinToString("") { "<br>" + esc(it) }}</html>")
            }
        }
        rows += "Namespace" to value(actions.place ?: b.namespace)
        b.job?.let { rows += "Deploy job" to value(it) }
        val grid = JPanel(dev.pipedeck.ui.common.ColumnsLayout(2, flexible = 1, hgap = 12, vgap = 1)).apply { isOpaque = false; alignmentX = 0f; border = JBUI.Borders.empty(4, 0, 2, 0) }
        rows.forEach { (k, v) ->
            grid.add(JBLabel(k).apply { font = smallFont(); foreground = UIUtil.getContextHelpForeground() })
            grid.add(v)
        }
        return grid
    }

    private fun value(text: String, color: java.awt.Color? = null, tooltip: String? = null) =
        MiddleText(text, font = smallFont(), color = color ?: UIUtil.getLabelForeground()).apply { tooltip?.let { toolTipText = it } }

    private fun notices(s: WorkloadSnapshot, ci: BuildStatus?, actions: Actions, collapsed: Boolean): List<JComponent> {
        val out = mutableListOf<JComponent>()
        s.failure?.let { out += failure(it, null, actions, error = true) }
        if (s.recreated) out += notice(AllIcons.General.Warning,
            "This Deployment was deleted and recreated since it was linked (different UID). Use Edit Link… to verify it again.")
        val d = s.deployment ?: return out
        val health = s.health
        // CI status and runtime health are separate facts; only their contrast is called out.
        when {
            ci == BuildStatus.SUCCEEDED && health == WorkloadHealth.DEGRADED ->
                out += notice(AllIcons.General.Warning, "CI succeeded, but the workload is degraded right now.")
            ci != null && ci in setOf(BuildStatus.FAILED, BuildStatus.ERRORED) && health == WorkloadHealth.READY ->
                out += notice(AllIcons.General.Information, "Ready, but the latest ${if (s.binding.job != null) "deploy job" else "CI"} build did not succeed.")
        }
        if (d.paused) out += notice(AllIcons.General.Information, "Rollouts are paused for this Deployment.")
        d.conditions.filter { c -> (c.type == "ReplicaFailure" && c.status == "True") || (c.type != "ReplicaFailure" && c.status != "True") }.forEach { c ->
            out += notice(AllIcons.General.Warning, "${c.type}: ${c.status}" + (c.reason?.let { " · $it" } ?: "") + (c.message?.let { " — $it" } ?: ""))
        }
        for ((r, f) in s.unavailable.toSortedMap()) {
            if (r in SECTION_RESOURCES) continue
            if (r in KubeAccess.REQUIRED) out += failure(f, "${r.label} could not be read, so pods are not shown", actions, error = false)
            else out += muted("${r.label} not shown: ${f.kind.title.lowercase()}.")
        }
        return out
    }

    /** PODS: an aligned grid (name shortened in the middle, ready, status, restarts, age, actions). */
    private fun pods(s: WorkloadSnapshot, now: Instant, actions: Actions): List<JComponent> {
        val pods = s.pods.orEmpty()
        val current = pods.count { it.current }
        val old = pods.size - current
        val events = ActionLink("Events") { actions.events() }.apply {
            font = smallFont(); toolTipText = "Recent events for the Deployment, its ReplicaSets and pods (opens in the editor)"
        }
        val title = JPanel(BorderLayout()).apply {
            isOpaque = false; alignmentX = 0f
            add(sectionTitle("PODS  ·  $current current" + (if (old > 0) ", $old old" else ""), "Pods of this Deployment; click a name for logs and events"), BorderLayout.WEST)
            val links = JPanel(com.intellij.ui.components.panels.HorizontalLayout(JBUI.scale(10))).apply {
                isOpaque = false
                actions.podsTable?.let { open ->
                    add(ActionLink("Table") { open() }.apply { font = smallFont(); toolTipText = "Open every pod in an editor tab: status, restarts, node, image, last termination" })
                }
                add(events)
            }
            add(JPanel(BorderLayout()).apply { isOpaque = false; border = JBUI.Borders.emptyTop(8); add(links, BorderLayout.EAST) }, BorderLayout.EAST)
        }
        if (pods.isEmpty()) return listOf(title, muted("No pods."))
        val grid = JPanel(dev.pipedeck.ui.common.ColumnsLayout(6, flexible = 0, right = setOf(1, 3))).apply { isOpaque = false; alignmentX = 0f; border = JBUI.Borders.emptyTop(2) }
        val hint = UIUtil.getContextHelpForeground()
        val hand = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR)
        fun small(t: String, color: java.awt.Color = hint) = JBLabel(t).apply { font = smallFont(); foreground = color }
        listOf("Pod", "Ready", "Status", "Restarts", "Age", "").forEach { h -> grid.add(small(h).apply { font = font.deriveFont(java.awt.Font.BOLD) }) }
        pods.forEach { p ->
            val total = p.app.size
            val icon = when {
                p.deleting -> StatusUi.icon(BuildStatus.ABORTED)
                p.problem -> AllIcons.General.Error
                total > 0 && p.readyCount == total && p.phase == "Running" -> StatusUi.icon(BuildStatus.SUCCEEDED)
                p.phase == "Succeeded" -> StatusUi.icon(BuildStatus.SUCCEEDED)
                else -> StatusUi.icon(BuildStatus.RUNNING)
            }
            lateinit var logs: ActionLink
            val name = MiddleText(p.name, icon, color = if (p.current) UIUtil.getLabelForeground() else hint).apply {
                toolTipText = podTooltip(p, now); cursor = hand
                accessibleContext.accessibleName = "Pod ${p.name}"
                addMouseListener(object : java.awt.event.MouseAdapter() {
                    override fun mouseClicked(e: java.awt.event.MouseEvent) { actions.pod(p, logs) }
                })
            }
            logs = ActionLink("Logs") { actions.pod(p, logs) }.apply {
                font = smallFont(); setDropDownLinkIcon()
                toolTipText = "Logs, previous logs and events for ${p.name}"
                accessibleContext.accessibleName = "Logs and events for pod ${p.name}"
            }
            val reason = (p.reason ?: p.phase) + if (!p.current) " · old" else ""
            grid.add(name)
            grid.add(small("${p.readyCount}/$total", UIUtil.getLabelForeground()))
            grid.add(small(reason, if (p.problem) RowColors.failure else hint))
            grid.add(small(if (p.restarts > 0) "${p.restarts}" else "–", if (p.restarts > 0) UIUtil.getLabelForeground() else hint))
            grid.add(small(WorkloadRules.age(p.created, now)))
            grid.add(flow(*listOfNotNull<JComponent>(logs, actions.podTerminal?.let { t ->
                icon(TERMINAL_ICON, "Open a Terminal tab with a shell command for ${p.name} typed in (kubectl exec; you press Enter)") { t(p) }
            }).toTypedArray()))
        }
        return listOf(title, grid)
    }

    private fun podTooltip(p: PodInfo, now: Instant): String = buildString {
        append("<html><b>${esc(p.name)}</b><br>")
        append(if (p.current) "Current revision" else "Older revision").append(p.replicaSet?.let { " · ReplicaSet ${esc(it)}" } ?: "")
        append("<br>Phase ${esc(p.phase)} · created ${WorkloadRules.age(p.created, now)} ago")
        for (c in p.containers) {
            append("<br><br><b>${esc(c.name)}</b>${if (c.init) " (init)" else ""} · ${if (c.ready) "ready" else "not ready"}")
            c.state?.let { append(" · ").append(esc(it)) }
            c.reason?.let { append(" (").append(esc(it)).append(")") }
            c.image?.let { append("<br>").append(esc(it)) }
            c.digest?.let { append("<br>").append(esc(it.take(19))).append("…") }
            if (c.restarts > 0) append("<br>${c.restarts} restarts")
            c.lastTerminationReason?.let { r ->
                append("<br>Last terminated: ").append(esc(r))
                c.lastTerminationExitCode?.let { append(", exit $it") }
                c.lastTerminatedAt?.let { append(", ${WorkloadRules.age(it, now)} ago") }
            }
            c.message?.takeIf { it.isNotBlank() }?.let { append("<br>").append(esc(StringUtil.shortenTextWithEllipsis(it, 160, 0))) }
        }
        append("<br><br><i>Click for logs and events</i></html>")
    }

    /** Shown in their own sections instead of the generic "not shown" notices. */
    private val SECTION_RESOURCES = setOf(KubeResource.HTTPROUTES, KubeResource.SERVICES, KubeResource.LEASES)

    /** TRAFFIC (HTTPRoutes), LEADER (Leases) and CONFIG (referenced ConfigMaps), each with an explicit empty/unavailable state. */
    private fun sections(s: WorkloadSnapshot, now: Instant, actions: Actions): List<JComponent> {
        val out = mutableListOf<JComponent>()
        out += sectionTitle("TRAFFIC", "HTTPRoutes (Gateway API) whose backends are Services selecting this Deployment's pods")
        val routes = s.routes
        when {
            KubeResource.HTTPROUTES in s.unsupported -> out += muted("This cluster has no Gateway API HTTPRoutes.")
            s.unavailable[KubeResource.HTTPROUTES] != null -> out += muted("HTTPRoutes not shown: ${s.unavailable.getValue(KubeResource.HTTPROUTES).kind.title.lowercase()}.")
            s.unavailable[KubeResource.SERVICES] != null -> out += muted("HTTPRoutes found, but Services could not be read to match them: ${s.unavailable.getValue(KubeResource.SERVICES).kind.title.lowercase()}.")
            routes == null -> out += muted("Not read yet.")
            routes.isEmpty() -> out += muted("No HTTPRoute sends traffic to this Deployment.")
            else -> routes.forEach { out += route(it) }
        }
        out += sectionTitle("LEADER", "Leases (leader election) held by this Deployment's pods")
        val leases = s.leases
        when {
            KubeResource.LEASES in s.unsupported -> out += muted("This cluster has no Leases.")
            s.unavailable[KubeResource.LEASES] != null -> out += muted("Leases not shown: ${s.unavailable.getValue(KubeResource.LEASES).kind.title.lowercase()}.")
            leases == null && s.pods == null -> out += muted("Pods are needed to match Lease holders.")
            leases == null -> out += muted("Not read yet.")
            leases.isEmpty() -> out += muted("No pod of this Deployment holds a Lease.")
            else -> leases.forEach { l ->
                val renewed = l.renewed?.let { "renewed ${WorkloadRules.age(it, now)} ago" } ?: "never renewed"
                val text = "${l.name} · held by ${l.pod} · $renewed" + (l.durationSeconds?.let { " (lease ${it}s)" } ?: "")
                out += if (l.overdue(now)) notice(AllIcons.General.Warning, "$text — renewal overdue, leadership may move")
                else muted(text, tooltip = esc("Holder identity ${l.holder}"))
            }
        }
        out += sectionTitle("CONFIG", "ConfigMaps and Secrets referenced by the pod template (env, envFrom, volumes)")
        val refs = s.deployment?.let { it.configMaps + it.secrets }.orEmpty()
        if (refs.isEmpty()) out += muted("The pod template references no ConfigMaps or Secrets.")
        refs.forEach { ref ->
            val link = ActionLink(ref.name) { actions.configMap(ref) }.apply {
                font = smallFont()
                setIcon(if (ref.secret) AllIcons.Nodes.Padlock else AllIcons.FileTypes.Yaml, false)
                toolTipText = "<html>" + (if (ref.secret) "Secret: open a read-only copy with its decoded values in the editor"
                    else "Open a read-only copy with its values in the editor") + "<br>${ref.usages.joinToString("<br>") { esc(it) }}</html>"
            }
            val usage = JBLabel(ref.usages.joinToString(", ") + if (ref.optional) " · optional" else "").apply {
                font = smallFont(); foreground = UIUtil.getContextHelpForeground()
            }
            out += flow(link, usage).apply { border = JBUI.Borders.emptyTop(2) }
        }
        return out
    }

    private fun sectionTitle(text: String, tooltip: String): JComponent = JBLabel(text).apply {
        font = smallFont().deriveFont(java.awt.Font.BOLD)
        foreground = UIUtil.getContextHelpForeground()
        border = JBUI.Borders.emptyTop(8)
        toolTipText = tooltip
        alignmentX = 0f
    }

    private fun route(r: RouteInfo): JComponent {
        val status = when {
            r.problem != null -> JBLabel(r.problem, AllIcons.General.Warning, javax.swing.SwingConstants.LEFT)
            r.accepted == true && r.resolved != false -> JBLabel("Accepted", AllIcons.General.InspectionsOK, javax.swing.SwingConstants.LEFT)
            else -> JBLabel("status not reported")
        }.apply { font = smallFont(); foreground = UIUtil.getContextHelpForeground() }
        val path = r.paths.firstOrNull()?.removeSuffix("*")?.takeIf { it.startsWith("/") } ?: "/"
        val hosts = r.hostnames.map { h ->
            if (h.startsWith("*")) JBLabel(h).apply { font = smallFont() } as JComponent
            else ActionLink(h) { com.intellij.ide.BrowserUtil.browse("https://$h$path") }.apply {
                font = smallFont(); toolTipText = "Open https://$h$path in the browser"
            }
        }.ifEmpty { listOf(JBLabel("(any hostname)").apply { font = smallFont() }) }
        val detail = listOfNotNull(
            "→ " + r.services.joinToString(", "),
            r.paths.takeIf { it.isNotEmpty() }?.joinToString(", ", prefix = "paths "),
            r.gateways.takeIf { it.isNotEmpty() }?.joinToString(", ", prefix = "via "),
        ).joinToString(" · ")
        return JPanel(VerticalLayout(0)).apply {
            isOpaque = false; alignmentX = 0f
            border = JBUI.Borders.emptyTop(2)
            add(flow(JBLabel(r.name, AllIcons.General.Web, javax.swing.SwingConstants.LEFT).apply { font = smallFont() }, status))
            add(flow(*hosts.toTypedArray()).apply { border = JBUI.Borders.emptyLeft(20) })
            add(muted(detail).apply { border = JBUI.Borders.empty(0, 20, 0, 0) })
        }
    }

    private fun failure(f: KubeFailure, prefix: String?, actions: Actions, error: Boolean): JComponent {
        val text = listOfNotNull(prefix, "${f.kind.title}: ${f.message}").joinToString(". ")
        val label = notice(if (error) AllIcons.General.Error else AllIcons.General.Warning, text)
        val hint = f.hint ?: return label
        return JPanel(VerticalLayout(0)).apply {
            isOpaque = false; alignmentX = 0f
            add(label)
            add(flow(
                JBLabel("Run yourself:").apply { font = smallFont(); foreground = UIUtil.getContextHelpForeground() },
                JBLabel(hint).apply { font = java.awt.Font(java.awt.Font.MONOSPACED, java.awt.Font.PLAIN, smallFont().size); setCopyable(true) },
                ActionLink("Copy") { actions.copy(hint) }.apply { font = smallFont() },
            ).apply { border = JBUI.Borders.emptyLeft(20) })
        }
    }

    internal fun notice(icon: Icon, text: String): JComponent {
        val color = if (icon == AllIcons.General.Error) JBColor.namedColor("Label.errorForeground", RowColors.failure) else UIUtil.getLabelForeground()
        return WrappingText.row(icon, text, UIUtil.getLabelFont(), color).apply { border = JBUI.Borders.emptyTop(3) }
    }

    internal fun muted(text: String, tooltip: String? = null): JComponent =
        WrappingText(text, smallFont(), UIUtil.getContextHelpForeground()).apply {
            border = JBUI.Borders.emptyTop(2)
            toolTipText = tooltip?.let { "<html>$it</html>" } ?: text
        }

    // InplaceButton reports the MouseEvent as the event source, so anchor popups on the button itself.
    internal fun icon(i: Icon, tooltip: String, run: (Component) -> Unit): JComponent {
        lateinit var button: com.intellij.ui.InplaceButton
        button = com.intellij.ui.InplaceButton(com.intellij.openapi.ui.popup.IconButton(tooltip, i)) { run(button) }
        return button
    }

    /** Client property on "observed … ago" labels: the binding id, so the section can update the age in place. */
    internal const val OBSERVED = "pipedeck.workload.observed"

    /**
     * Header title: bold [environment], then [name] (shortened with … when the card is narrow, full text on hover),
     * then a muted [suffix] such as "auto" or "Helm release".
     */
    internal fun title(environment: String, name: String?, suffix: String?, suffixTooltip: String?): JComponent {
        val box = JPanel().apply { layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.X_AXIS); isOpaque = false; alignmentX = 0f }
        fun shrinking(l: JBLabel) = l.apply { minimumSize = java.awt.Dimension(0, preferredSize.height); maximumSize = preferredSize }
        box.add(shrinking(JBLabel(environment).apply { font = font.deriveFont(java.awt.Font.BOLD); toolTipText = environment }))
        if (name != null) { box.add(javax.swing.Box.createHorizontalStrut(JBUI.scale(8))); box.add(shrinking(JBLabel(name).apply { toolTipText = name })) }
        if (suffix != null) {
            box.add(javax.swing.Box.createHorizontalStrut(JBUI.scale(8)))
            box.add(JBLabel(suffix).apply { foreground = UIUtil.getContextHelpForeground(); toolTipText = suffixTooltip; minimumSize = preferredSize; maximumSize = preferredSize })
        }
        box.add(javax.swing.Box.createHorizontalGlue())
        return box
    }

    internal fun flow(vararg parts: Component) = JPanel(HorizontalLayout(JBUI.scale(6))).apply {
        isOpaque = false; alignmentX = 0f
        parts.forEach { add(it) }
    }

    internal fun esc(t: String) = StringUtil.escapeXmlEntities(t)

    /** Unavailable reads in a stable order. */
    private fun Map<KubeResource, KubeFailure>.toSortedMap() = entries.sortedBy { it.key.ordinal }.associate { it.key to it.value }
}
