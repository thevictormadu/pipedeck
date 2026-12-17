package dev.pipedeck.ui.details

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.CollectionComboBoxModel
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.*
import dev.pipedeck.application.monitor.PipeDeckService
import dev.pipedeck.application.settings.AppSettings
import dev.pipedeck.application.workload.Verification
import dev.pipedeck.application.workload.WorkloadBinding
import dev.pipedeck.application.workload.WorkloadVerifier
import dev.pipedeck.infrastructure.kube.*
import kotlinx.coroutines.runBlocking
import java.time.Instant
import java.util.UUID
import javax.swing.JComponent
import javax.swing.event.DocumentEvent

/**
 * Links a pipeline (optionally one deploy job) to a Deployment in an explicit context and namespace. Saving needs a
 * successful read-only preview of exactly the chosen workload; nothing is guessed from names.
 */
class WorkloadLinkDialog(
    project: Project,
    private val pipelineGroup: String,
    private val pipelineName: String,
    jobs: List<String>,
    private val existing: WorkloadBinding?,
) : DialogWrapper(project) {
    private val service = PipeDeckService.getInstance(project)
    private val settings = AppSettings.getInstance().state
    private val envField = JBTextField(existing?.environment.orEmpty()).apply { emptyText.text = "e.g. dev, staging, prod" }
    private val jobBox = ComboBox(CollectionComboBoxModel(listOf<String?>(null) + jobs, existing?.job))
    private val contextModel = CollectionComboBoxModel(listOfNotNull((existing?.context ?: settings.kubeContext).ifEmpty { null }).toMutableList<String>())
    private val contextBox = ComboBox(contextModel).apply { isEditable = true; selectedItem = (existing?.context ?: settings.kubeContext).ifEmpty { null } }
    private val namespaceField = JBTextField(existing?.namespace ?: settings.kubeNamespace)
    private val deploymentModel = CollectionComboBoxModel(listOfNotNull(existing?.name).toMutableList<String>())
    private val deploymentBox = ComboBox(deploymentModel).apply { isEditable = true; selectedItem = existing?.name }
    private val containerModel = CollectionComboBoxModel(listOf<String?>(null) + listOfNotNull(existing?.container), existing?.container)
    private val containerBox = ComboBox(containerModel)
    private lateinit var preview: javax.swing.JEditorPane
    private lateinit var deploymentsInfo: javax.swing.JEditorPane
    private var verifyButton: JComponent? = null

    /** The workload the preview was made for; any change of context, namespace or name invalidates it. */
    private var verified: Pair<String, Verification.Verified>? = null
    private var token = 0

    init {
        title = if (existing == null) "Link Kubernetes Workload" else "Edit Kubernetes Workload Link"
        setOKButtonText("Save")
        jobBox.renderer = com.intellij.ui.dsl.listCellRenderer.textListCellRenderer<String?> { it ?: "Whole pipeline" }
        containerBox.renderer = com.intellij.ui.dsl.listCellRenderer.textListCellRenderer<String?> { it ?: "All containers" }
        contextBox.renderer = com.intellij.ui.dsl.listCellRenderer.textListCellRenderer<String?> { it ?: "Choose a context" }
        init()
        for (f in listOf(namespaceField, editor(contextBox), editor(deploymentBox))) f.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = invalidate()
        })
        contextBox.addActionListener { invalidate() }
        deploymentBox.addActionListener { invalidate() }
        loadContexts()
        if (existing != null) verify()
    }

    private fun editor(c: ComboBox<*>) = c.editor.editorComponent as javax.swing.text.JTextComponent

    private fun text(c: ComboBox<*>) = editor(c).text.trim()

    private fun scope() = KubeScope.of(text(contextBox), namespaceField.text)

    private fun target() = "${text(contextBox)}|${namespaceField.text.trim()}|${text(deploymentBox)}"

    override fun createCenterPanel(): JComponent = panel {
        row { comment("Pipeline <b>${esc(pipelineName)}</b>. PipeDeck will only read this workload: status, pods, logs and events.") }
        row("Environment:") { cell(envField).columns(COLUMNS_SHORT).comment("Your label for this link. Production is never assumed from names.") }
        row("Deploy job:") { cell(jobBox).comment("Optional: the job that deploys this workload.") }
        separator()
        row("Context:") { cell(contextBox).columns(COLUMNS_LARGE) }
        row("Namespace:") { cell(namespaceField).columns(COLUMNS_MEDIUM) }
        row("Deployment:") {
            cell(deploymentBox).columns(COLUMNS_MEDIUM)
            link("List Deployments") { loadDeployments() }
        }
        row("") { deploymentsInfo = comment("").component }
        row("Container:") { cell(containerBox).comment("Optional: the container whose logs open by default.") }
        row { verifyButton = button("Verify") { verify() }.component }
        row { preview = text("Verify the workload to see what PipeDeck will show.", MAX_LINE_LENGTH_WORD_WRAP).align(AlignX.FILL).component }
    }

    override fun getPreferredFocusedComponent(): JComponent = if (envField.text.isBlank()) envField else editor(deploymentBox)

    private fun invalidate() {
        if (verified != null && verified!!.first != target()) {
            verified = null
            preview.text = "Changed: verify again before saving."
        }
    }

    private fun background(work: suspend () -> Unit) = ApplicationManager.getApplication().executeOnPooledThread { runBlocking { work() } }

    private fun ui(f: () -> Unit) = ApplicationManager.getApplication().invokeLater(f, ModalityState.any())

    private fun loadContexts() = background {
        val r = service.kubectl.contexts()
        ui {
            if (r is KubeCall.Ok) {
                val current = text(contextBox)
                contextModel.replaceAll((r.value + listOfNotNull(current.ifEmpty { null })).distinct())
                contextBox.selectedItem = current.ifEmpty { null }
            }
        }
    }

    private fun loadDeployments() {
        val scope = scope() ?: run { deploymentsInfo.text = "Choose a context and enter a valid namespace first."; return }
        deploymentsInfo.text = "Listing Deployments in ${esc(scope.namespace)}…"
        background {
            val r = WorkloadVerifier.deployments(service.kubectl, scope)
            ui {
                when (r) {
                    is KubeCall.Ok -> {
                        val current = text(deploymentBox)
                        deploymentModel.replaceAll(r.value)
                        deploymentBox.selectedItem = current.ifEmpty { r.value.singleOrNull() }
                        deploymentsInfo.text = if (r.value.isEmpty()) "No Deployments in this namespace." else "${r.value.size} Deployment${if (r.value.size == 1) "" else "s"}"
                        if (deploymentBox.isShowing && r.value.size > 1 && current.isEmpty()) deploymentBox.showPopup()
                    }
                    is KubeCall.Failed -> deploymentsInfo.text = failure(r.failure)
                }
            }
        }
    }

    private fun verify() {
        val scope = scope() ?: run { preview.text = "Choose a context and enter a valid namespace (lowercase letters, digits and '-')."; return }
        val name = text(deploymentBox)
        if (name.isEmpty()) { preview.text = "Choose a Deployment."; return }
        val wanted = target()
        val my = ++token
        preview.text = "Reading Deployment ${esc(name)} in ${esc(scope.toString())}…"
        background {
            val r = WorkloadVerifier.verify(service.kubectl, scope, name)
            ui {
                if (my != token) return@ui
                when (r) {
                    is Verification.Problem -> { verified = null; preview.text = failure(r.failure) }
                    is Verification.Verified -> {
                        verified = wanted to r
                        val keep = containerBox.selectedItem as? String
                        containerModel.replaceAll(listOf<String?>(null) + r.facts.containers)
                        containerBox.selectedItem = keep?.takeIf { it in r.facts.containers } ?: r.facts.containers.singleOrNull()
                        preview.text = describe(scope, r)
                    }
                }
            }
        }
    }

    private fun describe(scope: KubeScope, v: Verification.Verified): String {
        val f = v.facts
        val recreated = existing?.uid != null && existing.context == scope.context && existing.namespace == scope.namespace &&
            existing.name == f.name && existing.uid != f.uid
        val optional = v.optional.entries.joinToString(" · ") { (r, fail) -> if (fail == null) "${r.label} ✓" else "${r.label}: ${esc(fail.kind.title.lowercase())}" }
        return "<b>✓ Deployment ${esc(f.name)}</b> in ${esc(scope.toString())}<br>" +
            "${f.ready}/${f.desired} ready · revision ${esc(f.revision ?: "unknown")} · containers ${esc(f.containers.joinToString())}<br>" +
            optional + (if (recreated) "<br><b>This Deployment was recreated since it was linked</b> (new UID); saving links the new one." else "")
    }

    override fun doValidate(): ValidationInfo? = when {
        envField.text.isBlank() -> ValidationInfo("Enter an environment label", envField)
        verified == null || verified!!.first != target() -> ValidationInfo("Verify the workload before saving", verifyButton)
        else -> null
    }

    override fun doOKAction() {
        val (_, v) = verified ?: return
        val scope = scope() ?: return
        val b = WorkloadBinding(
            id = existing?.id ?: UUID.randomUUID().toString(), pipelineGroup = pipelineGroup, job = jobBox.selectedItem as? String,
            environment = envField.text.trim(), context = scope.context, namespace = scope.namespace, name = v.facts.name,
            container = containerBox.selectedItem as? String, uid = v.facts.uid, verifiedAt = Instant.now(),
        )
        service.saveWorkloadBinding(b)?.let { setErrorText(it); return }
        settings.kubeContext = scope.context
        settings.kubeNamespace = scope.namespace
        super.doOKAction()
    }

    private fun failure(f: KubeFailure) = "<b>${esc(f.kind.title)}</b>: ${esc(f.message)}" + (f.hint?.let { " Run <code>${esc(it)}</code> in a terminal." } ?: "")

    private fun esc(t: String) = StringUtil.escapeXmlEntities(t)
}
