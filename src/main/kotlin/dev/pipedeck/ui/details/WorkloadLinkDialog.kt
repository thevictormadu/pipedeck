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
import dev.pipedeck.application.workload.KubeNamespaces
import dev.pipedeck.application.workload.Verification
import dev.pipedeck.application.workload.WorkloadSuggestion
import dev.pipedeck.application.workload.WorkloadBinding
import dev.pipedeck.application.workload.WorkloadVerifier
import dev.pipedeck.infrastructure.kube.*
import kotlinx.coroutines.runBlocking
import java.time.Instant
import java.util.UUID
import javax.swing.JComponent
import javax.swing.event.DocumentEvent

/**
 * Links a pipeline (optionally one deploy job) to a workload in an explicit context and namespace (decision 92): a Helm
 * release, with the Deployments to show ticked, or a Deployment without a release label. Saving needs a successful
 * read-only preview of exactly the chosen workload. A name-based suggestion only prefills the fields.
 */
class WorkloadLinkDialog(
    private val project: Project,
    private val pipelineGroup: String,
    private val pipelineName: String,
    jobs: List<String>,
    private val existing: WorkloadBinding?,
    /** Prefills a suggested Deployment; it is verified on open but still saved only by the user. */
    private val suggestion: WorkloadSuggestion? = null,
) : DialogWrapper(project) {
    private val service = PipeDeckService.getInstance(project)
    private val settings = AppSettings.getInstance().state
    private val defaultNamespace = KubeNamespaces.parse(settings.kubeNamespace).firstOrNull().orEmpty()
    private val envField = JBTextField(existing?.environment ?: suggestion?.environment.orEmpty()).apply { emptyText.text = "e.g. dev, staging, prod" }
    private val jobBox = ComboBox(CollectionComboBoxModel(listOf<String?>(null) + jobs,
        existing?.job ?: if (suggestion != null) jobs.singleOrNull { it == "deploy" } ?: jobs.singleOrNull { "deploy" in it.lowercase() } else null))
    private val initialContext = (existing?.context ?: suggestion?.context ?: settings.kubeContext).ifEmpty { null }
    private val contextModel = CollectionComboBoxModel(listOfNotNull(initialContext).toMutableList<String>())
    private val contextBox = dev.pipedeck.ui.common.SearchableComboBox(contextModel, "Kubernetes Context").apply { isEditable = true; selectedItem = initialContext }
    private val initialNamespace = existing?.namespace ?: suggestion?.namespace ?: defaultNamespace
    /** Configured namespaces to pick from; still editable so a namespace not in Settings can be typed. */
    private val namespaceModel = CollectionComboBoxModel(namespaceChoices(initialNamespace).toMutableList())
    private val namespaceBox = dev.pipedeck.ui.common.SearchableComboBox(namespaceModel, "Namespace").apply { isEditable = true; selectedItem = initialNamespace.ifEmpty { null } }
    private val deploymentModel = CollectionComboBoxModel(listOfNotNull(existing?.name ?: suggestion?.deployment).toMutableList<String>())
    private val deploymentBox = ComboBox(deploymentModel).apply { isEditable = true; selectedItem = existing?.name ?: suggestion?.deployment }
    private val containerModel = CollectionComboBoxModel(listOf<String?>(null) + listOfNotNull(existing?.container), existing?.container)
    private val containerBox = ComboBox(containerModel)
    private var containerRow: Row? = null
    private var checksRow: Row? = null
    /** One check box per Deployment of the verified release; unticked ones are saved as excluded. */
    private val checks = LinkedHashMap<String, com.intellij.ui.components.JBCheckBox>()
    private val checksPanel = javax.swing.JPanel(com.intellij.ui.components.panels.VerticalLayout(0)).apply { isOpaque = false }
    private lateinit var preview: javax.swing.JEditorPane
    private lateinit var deploymentsInfo: javax.swing.JEditorPane
    private var verifyButton: JComponent? = null

    /** The workload the preview was made for; any change of context, namespace or name invalidates it. */
    private var verified: Pair<String, Verification>? = null
    private var token = 0

    init {
        title = if (existing == null) "Link Kubernetes Workload" else "Edit Kubernetes Workload Link"
        setOKButtonText("Save")
        jobBox.renderer = com.intellij.ui.dsl.listCellRenderer.textListCellRenderer<String?> { it ?: "Whole pipeline" }
        containerBox.renderer = com.intellij.ui.dsl.listCellRenderer.textListCellRenderer<String?> { it ?: "All containers" }
        contextBox.renderer = com.intellij.ui.dsl.listCellRenderer.textListCellRenderer<String?> { it ?: "Choose a context" }
        init()
        for (f in listOf(editor(namespaceBox), editor(contextBox), editor(deploymentBox))) f.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = invalidate()
        })
        envField.document.addDocumentListener(object : DocumentAdapter() { override fun textChanged(e: DocumentEvent) = enableSaveWhenValid() })
        contextBox.addActionListener { invalidate() }
        namespaceBox.addActionListener { invalidate() }
        deploymentBox.addActionListener { invalidate() }
        showKind(null)
        loadContexts()
        if (existing != null || suggestion != null) verify()
    }

    private fun editor(c: ComboBox<*>) = c.editor.editorComponent as javax.swing.text.JTextComponent

    private fun text(c: ComboBox<*>) = editor(c).text.trim()

    private fun scope() = KubeScope.of(text(contextBox), text(namespaceBox))

    private fun target() = "${text(contextBox)}|${text(namespaceBox)}|${text(deploymentBox)}"

    /** Release: the Deployment checklist; Deployment: the container choice; null: neither until verified. */
    private fun showKind(v: Verification?) {
        checksRow?.visible(v is Verification.ReleaseVerified)
        containerRow?.visible(v is Verification.Verified)
        pack()
    }

    /** The user's namespaces, then the ones discovered under the same HNC parents (linking one adds it to the list). */
    private fun namespaceChoices(current: String): List<String> {
        val own = KubeNamespaces.parse(settings.kubeNamespace)
        val discovered = dev.pipedeck.application.workload.KubeDiscoveryService.getInstance().extraNamespaces(settings.kubeContext, own)
        return (own + listOfNotNull(current.trim().ifEmpty { null }) + discovered).distinct()
    }

    /** Opens PipeDeck settings over this dialog and offers any namespaces added there. */
    private fun openNamespaceSettings() {
        val current = text(namespaceBox)
        com.intellij.openapi.options.ShowSettingsUtil.getInstance()
            .showSettingsDialog(project, dev.pipedeck.ui.settings.PipeDeckConfigurable::class.java)
        val before = KubeNamespaces.parse(namespaceModel.items.joinToString(","))
        val choices = namespaceChoices(current)
        namespaceModel.replaceAll(choices)
        val added = choices - before.toSet()
        namespaceBox.selectedItem = if (current.isEmpty()) added.firstOrNull() ?: choices.firstOrNull() else current
    }

    override fun createCenterPanel(): JComponent = panel {
        row { comment("Pipeline <b>${esc(pipelineName)}</b>. PipeDeck will only read this workload: status, pods, logs and events.") }
        suggestion?.let { sg -> row { comment("Suggested because: ${esc(sg.reasons.joinToString("; "))}. Check it is the right workload before saving.") } }
        row("Environment:") { cell(envField).columns(COLUMNS_SHORT).comment("Your label for this link. Production is never assumed from names.") }
        row("Deploy job:") { cell(jobBox).comment("Optional: the job that deploys this workload.") }
        separator()
        row("Context:") { cell(contextBox).columns(COLUMNS_LARGE) }
        row("Namespace:") {
            cell(namespaceBox).columns(COLUMNS_MEDIUM)
            link("Add in Settings…") { openNamespaceSettings() }
        }
        row("Workload:") {
            cell(deploymentBox).columns(COLUMNS_MEDIUM)
            link("List Workloads") { loadWorkloads() }
        }
        row("") { deploymentsInfo = comment("A Helm release (all Deployments and test pods labelled ${WorkloadBinding.RELEASE_LABEL}), or a Deployment without that label.").component }
        checksRow = row("Show:") { cell(checksPanel).comment("Untick Deployments you don't want on the card. Deployments the chart adds later are shown.") }
        containerRow = row("Container:") { cell(containerBox).comment("Optional: the container whose logs open by default.") }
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

    private fun loadWorkloads() {
        val scope = scope() ?: run { deploymentsInfo.text = "Choose a context and enter a valid namespace first."; return }
        deploymentsInfo.text = "Listing workloads in ${esc(scope.namespace)}…"
        background {
            val r = WorkloadVerifier.workloads(service.kubectl, scope)
            ui {
                when (r) {
                    is KubeCall.Ok -> {
                        val current = text(deploymentBox)
                        val names = r.value.names
                        deploymentModel.replaceAll(names)
                        deploymentBox.selectedItem = current.ifEmpty { names.singleOrNull() }
                        val rel = r.value.releases.size
                        val single = r.value.single.size
                        deploymentsInfo.text = if (names.isEmpty()) "No Deployments in this namespace."
                            else "$rel Helm release${if (rel == 1) "" else "s"}" + (if (single > 0) ", $single Deployment${if (single == 1) "" else "s"} without a release" else "")
                        if (deploymentBox.isShowing && names.size > 1 && current.isEmpty()) deploymentBox.showPopup()
                    }
                    is KubeCall.Failed -> deploymentsInfo.text = failure(r.failure)
                }
            }
        }
    }

    private fun verify() {
        val scope = scope() ?: run { preview.text = "Choose a context and enter a valid namespace (lowercase letters, digits and '-')."; return }
        val name = text(deploymentBox)
        if (name.isEmpty()) { preview.text = "Choose a workload."; return }
        val my = ++token
        preview.text = "Reading ${esc(name)} in ${esc(scope.toString())}…"
        background {
            val (v, only) = resolve(scope, name)
            ui {
                if (my != token) return@ui
                when (v) {
                    is Verification.Problem -> { verified = null; showKind(null); preview.text = failure(v.failure) }
                    is Verification.ReleaseVerified -> {
                        // A Deployment name of a release (e.g. an older Deployment link) becomes that release.
                        if (v.facts.name != name) deploymentBox.selectedItem = v.facts.name
                        verified = target() to v
                        fillChecks(v.facts, only)
                        preview.text = describeRelease(scope, v.facts, only)
                        showKind(v)
                        enableSaveWhenValid()
                    }
                    is Verification.Verified -> {
                        verified = target() to v
                        val keep = containerBox.selectedItem as? String
                        containerModel.replaceAll(listOf<String?>(null) + v.facts.containers)
                        containerBox.selectedItem = keep?.takeIf { it in v.facts.containers } ?: v.facts.containers.singleOrNull()
                        preview.text = describe(scope, v)
                        showKind(v)
                        enableSaveWhenValid()
                    }
                }
            }
        }
    }

    /**
     * The release named [name]; else the Deployment [name], or its release when it has one (with only it ticked).
     * Returns the verification and, for a release reached through one Deployment, that Deployment.
     */
    private suspend fun resolve(scope: KubeScope, name: String): Pair<Verification, String?> {
        val release = dev.pipedeck.application.workload.ReleaseVerifier.verify(service.kubectl, scope, name)
        if (release !is Verification.Problem || release.failure.kind !in setOf(KubeFailureKind.NOT_FOUND, KubeFailureKind.REJECTED)) return release to null
        val d = WorkloadVerifier.verify(service.kubectl, scope, name)
        val owner = (d as? Verification.Verified)?.facts?.release ?: return d to null
        val r = dev.pipedeck.application.workload.ReleaseVerifier.verify(service.kubectl, scope, owner)
        return if (r is Verification.ReleaseVerified) r to name else d to null
    }

    private fun fillChecks(f: dev.pipedeck.application.workload.ReleaseFacts, only: String?) {
        val previous = existing?.takeIf { it.isRelease && it.name == f.name && it.context == text(contextBox) && it.namespace == text(namespaceBox) }
        checks.clear(); checksPanel.removeAll()
        for (d in f.deployments) {
            val ticked = when {
                only != null -> d.name == only
                previous != null -> d.name !in previous.excluded
                else -> true
            }
            val box = com.intellij.ui.components.JBCheckBox("${d.name}  ${d.ready}/${d.desired}" + if (d.desired == 0) " (scaled to 0)" else "", ticked)
            box.addActionListener { enableSaveWhenValid() }
            checks[d.name] = box
            checksPanel.add(box)
        }
        checksPanel.revalidate()
    }

    private fun describeRelease(scope: KubeScope, f: dev.pipedeck.application.workload.ReleaseFacts, only: String?): String {
        val zero = f.deployments.count { it.desired == 0 }
        return "<b>✓ Helm release ${esc(f.name)}</b> in ${esc(scope.toString())}<br>" +
            (if (only != null) "Deployment ${esc(only)} belongs to this release; tick its other Deployments to show them too.<br>" else "") +
            "${f.deployments.size} Deployment${if (f.deployments.size == 1) "" else "s"}" + (if (zero > 0) ", $zero scaled to 0 (shown folded)" else "") + "<br>" +
            if (f.tests.isEmpty()) "No Helm test pods right now (Helm deletes tests that pass)." else "Helm test pods: ${f.tests.joinToString { "${esc(it.name)} (${esc(it.phase)})" }}"
    }

    private fun describe(scope: KubeScope, v: Verification.Verified): String {
        val f = v.facts
        val recreated = existing?.uid != null && existing.context == scope.context && existing.namespace == scope.namespace &&
            existing.name == f.name && existing.uid != f.uid
        val optional = v.optional.entries.joinToString(" · ") { (r, fail) -> if (fail == null) "${r.label} ✓" else "${r.label}: ${esc(fail.kind.title.lowercase())}" }
        return "<b>✓ Deployment ${esc(f.name)}</b> in ${esc(scope.toString())}<br>" +
            (if (f.release == null) "No Helm release label, so it is linked on its own.<br>" else "") +
            "${f.ready}/${f.desired} ready · revision ${esc(f.revision ?: "unknown")} · containers ${esc(f.containers.joinToString())}<br>" +
            optional + (if (recreated) "<br><b>This Deployment was recreated since it was linked</b> (new UID); saving links the new one." else "")
    }

    /** A Save pressed before Verify finished leaves Save disabled with an error; clear both once everything is valid. */
    private fun enableSaveWhenValid() {
        if (doValidateAll().isEmpty()) { setErrorInfoAll(emptyList()); isOKActionEnabled = true }
    }

    override fun doValidate(): ValidationInfo? = when {
        envField.text.isBlank() -> ValidationInfo("Enter an environment label", envField)
        verified == null || verified!!.first != target() -> ValidationInfo("Verify the workload before saving", verifyButton)
        verified!!.second is Verification.ReleaseVerified && checks.values.none { it.isSelected } &&
            (verified!!.second as Verification.ReleaseVerified).facts.tests.isEmpty() -> ValidationInfo("Tick at least one Deployment", checksPanel)
        else -> null
    }

    override fun doOKAction() {
        val (_, verification) = verified ?: return
        val scope = scope() ?: return
        if (verification is Verification.ReleaseVerified) {
            val b = WorkloadBinding(
                id = existing?.id ?: UUID.randomUUID().toString(), pipelineGroup = pipelineGroup, job = jobBox.selectedItem as? String,
                environment = envField.text.trim(), context = scope.context, namespace = scope.namespace, name = verification.facts.name,
                container = null, uid = null, verifiedAt = Instant.now(), kind = WorkloadBinding.KIND_RELEASE,
                excluded = checks.filterValues { !it.isSelected }.keys.toList(),
            )
            service.saveWorkloadBinding(b)?.let { setErrorText(it); return }
            settings.kubeContext = scope.context
            settings.kubeNamespace = KubeNamespaces.join(KubeNamespaces.parse(settings.kubeNamespace) + scope.namespace)
            super.doOKAction()
            return
        }
        val v = verification as? Verification.Verified ?: return
        val b = WorkloadBinding(
            id = existing?.id ?: UUID.randomUUID().toString(), pipelineGroup = pipelineGroup, job = jobBox.selectedItem as? String,
            environment = envField.text.trim(), context = scope.context, namespace = scope.namespace, name = v.facts.name,
            container = containerBox.selectedItem as? String, uid = v.facts.uid, verifiedAt = Instant.now(),
        )
        service.saveWorkloadBinding(b)?.let { setErrorText(it); return }
        settings.kubeContext = scope.context
        settings.kubeNamespace = KubeNamespaces.join(KubeNamespaces.parse(settings.kubeNamespace) + scope.namespace)
        super.doOKAction()
    }

    private fun failure(f: KubeFailure) = "<b>${esc(f.kind.title)}</b>: ${esc(f.message)}" + (f.hint?.let { " Run <code>${esc(it)}</code> in a terminal." } ?: "")

    private fun esc(t: String) = StringUtil.escapeXmlEntities(t)
}
