package dev.pipedeck.application.workload

import dev.pipedeck.application.settings.ProjectSettings.WorkloadBindingState
import java.time.Instant

/** Converts and validates the persisted bindings. Invalid entries (hand-edited workspace files) are dropped on read. */
object WorkloadBindingStore {
    fun read(states: List<WorkloadBindingState>): List<WorkloadBinding> = states.mapNotNull { s ->
        WorkloadBinding(
            id = s.id, pipelineGroup = s.pipelineGroup, job = s.job.ifBlank { null }, environment = s.environment,
            context = s.context, namespace = s.namespace, name = s.name, container = s.container.ifBlank { null },
            uid = s.uid.ifBlank { null }, verifiedAt = s.verifiedAtMillis.takeIf { it > 0 }?.let { Instant.ofEpochMilli(it) },
            kind = s.kind, provenance = s.provenance, excluded = s.excluded.filter { it.isNotBlank() },
        ).takeIf { valid(it) }
    }

    fun write(b: WorkloadBinding) = WorkloadBindingState().apply {
        id = b.id; pipelineGroup = b.pipelineGroup; job = b.job.orEmpty(); environment = b.environment
        context = b.context; namespace = b.namespace; kind = b.kind; name = b.name; container = b.container.orEmpty()
        uid = b.uid.orEmpty(); verifiedAtMillis = b.verifiedAt?.toEpochMilli() ?: 0; provenance = b.provenance
        excluded = b.excluded.toMutableList()
    }

    fun valid(b: WorkloadBinding) = b.id.isNotBlank() && b.pipelineGroup.isNotBlank() && b.environment.isNotBlank() &&
        dev.pipedeck.infrastructure.kube.KubeScope.of(b.context, b.namespace) == b.scope && when (b.kind) {
            WorkloadBinding.KIND_DEPLOYMENT -> dev.pipedeck.infrastructure.kube.KubeScope.validName(b.name)
            WorkloadBinding.KIND_RELEASE -> b.name.isNotBlank() && !b.id.contains('/') && dev.pipedeck.infrastructure.kube.KubeScope.validSelector(b.releaseSelector)
            else -> false
        }

    /** Adds or replaces (same id) a binding. The same pipeline may not link the same workload twice. */
    fun upsert(all: List<WorkloadBinding>, b: WorkloadBinding): Result<List<WorkloadBinding>> {
        if (!valid(b)) return Result.failure(IllegalArgumentException("Incomplete workload link"))
        if (all.any { it.id != b.id && it.pipelineGroup == b.pipelineGroup && it.target == b.target })
            return Result.failure(IllegalArgumentException("This pipeline is already linked to ${b.name} in ${b.namespace}"))
        val i = all.indexOfFirst { it.id == b.id }
        return Result.success(if (i < 0) all + b else all.toMutableList().also { it[i] = b })
    }
}
