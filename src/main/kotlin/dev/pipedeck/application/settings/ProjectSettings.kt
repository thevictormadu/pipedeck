package dev.pipedeck.application.settings

import com.intellij.openapi.components.*
import com.intellij.openapi.project.Project

/** Personal, non-secret per-project state (stored in workspace file, never shared via VCS). */
@Service(Service.Level.PROJECT)
@State(name = "PipeDeckProject", storages = [Storage(StoragePathMacros.WORKSPACE_FILE)])
class ProjectSettings : PersistentStateComponent<ProjectSettings.State> {
    class State {
        var favourites: MutableList<String> = mutableListOf()
        var subscribed: MutableList<String> = mutableListOf()
        /** Pipeline group key to the branch it builds (blank when unknown); user-approved, never inferred. */
        var linkedPipelines: MutableMap<String, String> = mutableMapOf()
        /** Pipeline group key to the Git root path it builds (absent = the only root). */
        var linkedRoots: MutableMap<String, String> = mutableMapOf()
        /** Pipeline group key to the Concourse Git resource that fetches this project's code. */
        var linkedResources: MutableMap<String, String> = mutableMapOf()
        /** Pipeline group keys whose "builds this project" suggestion the user dismissed. */
        var dismissedDiscoveries: MutableList<String> = mutableListOf()
        /** Pipeline group keys the user opened in the Pipelines list (groups start collapsed), kept across restarts. */
        var expandedGroups: MutableList<String> = mutableListOf()
        /** User-confirmed pipeline → Kubernetes workload links (personal, never shared). */
        var workloadBindings: MutableList<WorkloadBindingState> = mutableListOf()
        /** "pipelineGroup|context|namespace|deployment" workload suggestions the user dismissed. */
        var dismissedWorkloadSuggestions: MutableList<String> = mutableListOf()
        /** "pipelineGroup|context|namespace|deployment" links PipeDeck made automatically; never made again once removed. */
        var autoLinkedWorkloads: MutableList<String> = mutableListOf()
        /** Workload link ids whose health changes are notified (PD-066); opt-in per link. */
        var watchedWorkloads: MutableList<String> = mutableListOf()
        /** Pipelines list sort, grouping and filter chips (never search text); see PipelineViewStore. */
        var pipelinesView: MutableMap<String, String> = mutableMapOf()
        /** The user agreed to send masked log excerpts to their AI CLI from this project (decision 76). */
        var aiConsent: Boolean = false
    }

    /** Serialisable form of [dev.pipedeck.application.workload.WorkloadBinding]. */
    class WorkloadBindingState {
        var id: String = ""
        var pipelineGroup: String = ""
        var job: String = ""
        var environment: String = ""
        var context: String = ""
        var namespace: String = ""
        var kind: String = "Deployment"
        var name: String = ""
        var container: String = ""
        var uid: String = ""
        var verifiedAtMillis: Long = 0
        var provenance: String = "manual"
        /** Release links: unticked Deployments. */
        var excluded: MutableList<String> = mutableListOf()
    }

    private var state = State()
    override fun getState(): State = state
    override fun loadState(state: State) {
        LOG.info("PipeDeck project settings loaded: ${state.workloadBindings.size} workload links, ${state.favourites.size} favourites")
        this.state = state
    }

    companion object {
        private val LOG = com.intellij.openapi.diagnostic.logger<ProjectSettings>()
        fun getInstance(project: Project): ProjectSettings = project.getService(ProjectSettings::class.java)
    }
}
