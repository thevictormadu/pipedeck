package dev.pipedeck.ui.settings

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.CollectionComboBoxModel
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.*
import dev.pipedeck.application.settings.AppSettings
import dev.pipedeck.infrastructure.cli.Executables
import dev.pipedeck.infrastructure.cli.ProcessCommandRunner
import dev.pipedeck.infrastructure.kube.*
import kotlinx.coroutines.runBlocking

/**
 * Kubernetes settings: off by default; kubectl path, a context from the kubeconfig and a namespace typed by the user,
 * plus an explicit read-only "Check Access". Nothing here changes the kubeconfig or the current context.
 */
internal class KubernetesForm(private val s: AppSettings.State) {
    private val enabled = JBCheckBox("Show Kubernetes runtime status for linked pipelines")
    private val pathField = JBTextField()
    private val contextModel = CollectionComboBoxModel<String>()
    private val contextBox = ComboBox(contextModel).apply { isEditable = true }
    private val namespaceField = JBTextField()
    private lateinit var contextInfo: javax.swing.JEditorPane
    private lateinit var result: javax.swing.JEditorPane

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
            row("") { contextInfo = comment("", MAX_LINE_LENGTH_WORD_WRAP).component }
            row("Namespace:") {
                cell(namespaceField).bindText(s::kubeNamespace).columns(COLUMNS_MEDIUM)
                    .comment("Typed by you; PipeDeck never lists namespaces.")
            }
            row { button("Check Access") { check() } }
            row { result = text("", MAX_LINE_LENGTH_WORD_WRAP).align(AlignX.FILL).component }
            row {
                comment(
                    maxLineLength = MAX_LINE_LENGTH_WORD_WRAP,
                    comment = "Read-only: PipeDeck runs only <code>kubectl get</code> (Deployments, ReplicaSets, Pods, Events, HTTPRoutes, Leases), " +
                        "<code>logs</code> and <code>version</code>, always with <code>--context</code> and <code>--namespace</code>. " +
                        "It never switches or edits your kubeconfig, reads Secrets, runs <code>exec</code> or changes anything in the cluster.",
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

    private fun check() {
        val scope = KubeScope.of(currentContext(), namespaceField.text)
        if (scope == null) {
            result.text = "Choose a context and enter a valid namespace (lowercase letters, digits and '-')."
            return
        }
        result.text = "Checking ${esc(scope.toString())}…"
        background {
            val report = KubeAccess.check(cli(), scope)
            ui { result.text = render(report) }
        }
    }

    private fun render(r: KubeAccess.Report): String {
        r.blocking?.let { return failure(it) }
        val server = (r.server as? KubeCall.Ok)?.value?.let { "Kubernetes ${esc(it)} · " } ?: ""
        val lines = KubeResource.entries.joinToString("<br>") { res ->
            when (val o = r.resources[res]) {
                is KubeAccess.Outcome.Allowed -> "✓ ${res.label} (${o.count})"
                is KubeAccess.Outcome.Failed -> when (o.failure.kind) {
                    KubeFailureKind.UNSUPPORTED -> "– ${res.label}: not available on this cluster"
                    KubeFailureKind.FORBIDDEN -> "✗ ${res.label}: not allowed"
                    else -> "✗ ${res.label}: ${esc(o.failure.message)}"
                }
                null -> "? ${res.label}"
            }
        }
        val verdict = if (r.usable) "<b>Ready</b> to show workloads in this namespace."
        else "<b>Not usable:</b> PipeDeck needs read access to Deployments, ReplicaSets and Pods here."
        return "$server${esc(r.scope.toString())}<br>$lines<br>$verdict"
    }

    private fun failure(f: KubeFailure) = "<b>${esc(f.kind.title)}</b>: ${esc(f.message)}" +
        (f.hint?.let { " Run <code>${esc(it)}</code> in a terminal." } ?: "")

    private fun esc(t: String) = StringUtil.escapeXmlEntities(t)
}
