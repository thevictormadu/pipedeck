package dev.pipedeck.ui.settings

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.CollectionComboBoxModel
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.dsl.builder.*
import dev.pipedeck.application.settings.AppSettings
import dev.pipedeck.infrastructure.cli.Executables
import dev.pipedeck.infrastructure.cli.ProcessCommandRunner
import dev.pipedeck.infrastructure.kube.*
import dev.pipedeck.application.workload.KubeNamespaces
import kotlinx.coroutines.runBlocking

/**
 * Kubernetes settings: off by default; kubectl path, a context from the kubeconfig and a namespace typed by the user,
 * plus an explicit read-only "Check Access". Nothing here changes the kubeconfig or the current context.
 */
internal class KubernetesForm(private val s: AppSettings.State) {
    private val enabled = JBCheckBox("Show Kubernetes runtime status for linked pipelines")
    private val pathField = ExecutableField.create("kubectl executable") { (Executables.resolve("kubectl", null) as? Executables.Resolution.Found)?.path?.toString() }
    private val contextModel = CollectionComboBoxModel<String>()
    private val contextBox = dev.pipedeck.ui.common.SearchableComboBox(contextModel, "Kubernetes Context").apply { isEditable = true }
    private val namespaces = dev.pipedeck.ui.common.PillInput("Type a namespace and press Enter", ::namespaceProblem)
    private lateinit var contextInfo: javax.swing.JEditorPane
    private lateinit var result: javax.swing.JEditorPane
    private lateinit var discovery: javax.swing.JEditorPane
    private val discoveryService get() = dev.pipedeck.application.workload.KubeDiscoveryService.getInstance()

    fun build(panel: Panel) = with(panel) {
        row { cell(enabled).bindSelected(s::kubernetesEnabled).comment("Off by default. Shows Deployment readiness, pods, logs and events next to the pipelines you link.") }
        rowsRange {
            row("kubectl executable:") { cell(pathField).bindText(s::kubectlPath).columns(COLUMNS_LARGE).comment(detectedComment()) }
            row("Context:") {
                cell(contextBox).bind(
                    { (it.editor.item as? String).orEmpty().trim() }, { c, v -> c.selectedItem = v.ifEmpty { null } },
                    MutableProperty({ s.kubeContext }, { s.kubeContext = it }),
                ).columns(COLUMNS_LARGE)
                link("Reload") { loadContexts() }
            }
            row("") { contextInfo = comment("", MAX_LINE_LENGTH_WORD_WRAP).align(AlignX.FILL).resizableColumn().component }
            row("Namespaces:") {
                cell(namespaces).bind(
                    { KubeNamespaces.join(it.valuesIncludingTyped()) }, { c, v -> c.values = KubeNamespaces.parse(v) },
                    MutableProperty({ s.kubeNamespace }, { s.kubeNamespace = it }),
                ).align(AlignX.FILL)
                    .comment("Type one namespace and press Enter; add as many as you like. PipeDeck never lists namespaces. " +
                        "Deployments here named like a pipeline are suggested in its RUNTIME section; one with exactly the pipeline's name is linked automatically.")
            }
            row("") {
                discovery = comment(discoveryText(), MAX_LINE_LENGTH_WORD_WRAP).component.also(::followDiscovery)
                link("Rediscover now") { rediscover() }.applyToComponent { toolTipText = "Reads the namespace hierarchy again and lists Deployment names in every namespace found" }
            }
            row { button("Check Access") { check() } }
            row { result = text("", MAX_LINE_LENGTH_WORD_WRAP).align(AlignX.FILL).component }
            row {
                comment(
                    maxLineLength = MAX_LINE_LENGTH_WORD_WRAP,
                    comment = "Read-only: PipeDeck runs only <code>kubectl get</code> (Deployments, ReplicaSets, Pods, Events, Services, HTTPRoutes, Leases, and by name, when you open one, the ConfigMaps and Secrets a linked Deployment references, and the HNC <code>hierarchyconfigurations</code> of your namespaces), " +
                        "<code>logs</code> and <code>version</code>, always with <code>--context</code> and <code>--namespace</code>. " +
                        "It never switches or edits your kubeconfig, lists Secrets, runs <code>exec</code> or changes anything in the cluster.",
                )
            }
        }.enabledIf(object : com.intellij.ui.layout.ComponentPredicate() {
            override fun invoke() = enabled.isSelected
            override fun addListener(listener: (Boolean) -> Unit) = enabled.addItemListener { listener(invoke()) }
        })
        contextBox.renderer = com.intellij.ui.dsl.listCellRenderer.textListCellRenderer<String?> { it ?: "Choose a context" }
        enabled.addActionListener { if (enabled.isSelected && contextModel.size == 0) loadContexts() }
        if (s.kubernetesEnabled) loadContexts()
    }

    private fun detectedComment(): String = when (val r = Executables.resolve("kubectl", null)) {
        is Executables.Resolution.Found -> "Leave empty to use the detected ${esc(r.path.toString())}"
        is Executables.Resolution.NotFound -> "kubectl was not found on PATH; enter its absolute path."
    }

    private fun cli() = KubectlCli(ProcessCommandRunner(maxConcurrent = 3)) { pathField.text }

    private fun background(work: suspend () -> Unit) = ApplicationManager.getApplication().executeOnPooledThread { runBlocking { work() } }

    private fun ui(f: () -> Unit) = ApplicationManager.getApplication().invokeLater(f, ModalityState.any())

    private fun currentContext() = (contextBox.editor.item as? String).orEmpty().trim()

    private fun loadContexts() {
        contextInfo.text = "Reading kubeconfig contexts…"
        background {
            val version = cli().clientVersion()
            val r = cli().contexts()
            ui {
                val saved = currentContext().ifEmpty { s.kubeContext }.ifEmpty { null }
                when (r) {
                    is KubeCall.Ok -> {
                        contextModel.replaceAll((r.value + listOfNotNull(saved)).distinct())
                        contextBox.selectedItem = saved
                        contextInfo.text = esc("${r.value.size} contexts in your kubeconfig" + ((version as? KubeCall.Ok)?.let { " · kubectl ${it.value}" } ?: ""))
                    }
                    is KubeCall.Failed -> {
                        contextModel.replaceAll(listOfNotNull(saved))
                        contextBox.selectedItem = saved
                        contextInfo.text = esc(r.failure.message)
                    }
                }
            }
        }
    }

    private fun discoveryText(): String {
        discoveryService.progress?.let { return "Discovering namespaces and listing Deployments… ${it.done} of ${it.total}" }
        if (discoveryService.scanning) return "Discovering namespaces…"
        val d = discoveryService.discovered(currentContext().ifEmpty { s.kubeContext })
            ?: return "Namespaces under the same parent (HNC) are discovered in the background after you save."
        val ago = com.intellij.util.text.DateFormatUtil.formatPrettyDateTime(d.at.toEpochMilli())
        val f = d.failure
        val pending = namespaces.valuesIncludingTyped().filter { it !in d.seeds && it !in d.namespaces }
        if (pending.isNotEmpty()) return "Not discovered yet: ${esc(pending.joinToString())}. Discovery runs when you save."
        return when {
            f != null && d.namespaces.isEmpty() && f.kind in setOf(KubeFailureKind.UNSUPPORTED, KubeFailureKind.FORBIDDEN, KubeFailureKind.NOT_FOUND) ->
                "No namespace hierarchy (HNC) readable on this cluster, so only the namespaces above are searched."
            f != null && d.namespaces.isEmpty() -> "Namespace discovery failed (${esc(f.kind.title.lowercase())}) · $ago"
            d.namespaces.isEmpty() -> "No other namespaces found under the same parent · $ago"
            else -> "Found ${d.namespaces.size} namespaces under ${esc(d.parents.keys.joinToString())} via HNC; " +
                "their Deployments are suggested too · $ago"
        }
    }

    /** Keeps the status line current while the settings page shows (scans also start on save and after pipelines load). */
    private fun followDiscovery(pane: javax.swing.JEditorPane) {
        val timer = javax.swing.Timer(1_000) {
            val text = discoveryText()
            if (text != lastDiscoveryText) { lastDiscoveryText = text; pane.text = text }
        }
        pane.addHierarchyListener { e ->
            if (e.changeFlags and java.awt.event.HierarchyEvent.SHOWING_CHANGED.toLong() != 0L) {
                if (pane.isShowing) timer.start() else timer.stop()
            }
        }
    }

    private var lastDiscoveryText: String? = null

    private fun rediscover() {
        namespaces.commit()
        val context = currentContext()
        discoveryService.scan(context, namespaces.values, force = true) { enabled.isSelected && currentContext() == context }
        discovery.text = discoveryText()
        background {
            // Settings have no lifecycle hook here; follow the scan for at most 10 minutes.
            repeat(1_200) {
                kotlinx.coroutines.delay(500)
                ui { discovery.text = discoveryText() }
                if (!discoveryService.scanning) return@background
            }
        }
    }

    private fun check() {
        namespaces.commit()
        val scopes = namespaces.values.mapNotNull { KubeScope.of(currentContext(), it) }
        if (scopes.isEmpty()) {
            result.text = "Choose a context and enter at least one valid namespace (lowercase letters, digits and '-')."
            return
        }
        result.text = "Checking ${esc(scopes.joinToString { it.namespace })}…"
        background {
            val cli = cli()
            val reports = mutableListOf<KubeAccess.Report>()
            for (scope in scopes) {
                val r = KubeAccess.check(cli, scope)
                reports += r
                if (r.blocking != null) break // cluster-level problem (sign-in, unreachable): the same for every namespace
            }
            ui { result.text = reports.joinToString("<br><br>") { render(it) } }
        }
    }

    private fun render(r: KubeAccess.Report): String {
        r.blocking?.let { return "${esc(r.scope.toString())}: " + failure(it) }
        val server = (r.server as? KubeCall.Ok)?.value?.let { "Kubernetes ${esc(it)} · " } ?: ""
        val lines = KubeResource.entries.filter { it != KubeResource.HIERARCHY }.joinToString("<br>") { res ->
            when (val o = r.resources[res]) {
                is KubeAccess.Outcome.Allowed -> "✓ ${res.label} (${o.count})"
                is KubeAccess.Outcome.Failed -> when (o.failure.kind) {
                    KubeFailureKind.UNSUPPORTED -> "– ${res.label}: not available on this cluster"
                    KubeFailureKind.FORBIDDEN -> "✗ ${res.label}: not allowed"
                    else -> "✗ ${res.label}: ${esc(o.failure.message)}"
                }
                null -> if (res.byNameOnly) "· ${res.label}: read by name when you open one (not checked here)" else "? ${res.label}"
            }
        }
        val verdict = if (r.usable) "<b>Ready</b> to show workloads in this namespace."
        else "<b>Not usable:</b> PipeDeck needs read access to Deployments, ReplicaSets and Pods here."
        return "$server${esc(r.scope.toString())}<br>$lines<br>$verdict"
    }

    private fun failure(f: KubeFailure) = "<b>${esc(f.kind.title)}</b>: ${esc(f.message)}" +
        (f.hint?.let { " Run <code>${esc(it)}</code> in a terminal." } ?: "")

    private fun esc(t: String) = StringUtil.escapeXmlEntities(t)

    private fun namespaceProblem(n: String): String? = when {
        n.isEmpty() -> null
        n.length > 63 -> "a namespace has at most 63 characters"
        !KubeScope.validNamespace(n) -> "use lowercase letters, digits and '-', starting and ending with a letter or digit"
        else -> null
    }
}
