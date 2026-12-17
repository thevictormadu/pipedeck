package dev.pipedeck.infrastructure.kube

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/**
 * Read-only access check for one context and namespace: the server version, then one `get -o json` per resource
 * type PipeDeck uses. Answers what the user may see; it never asks the API server to evaluate permissions on
 * its behalf and never lists namespaces (often forbidden; the namespace is always entered by the user).
 */
object KubeAccess {
    sealed interface Outcome {
        data class Allowed(val count: Int) : Outcome
        data class Failed(val failure: KubeFailure) : Outcome
    }

    data class Report(val scope: KubeScope, val server: KubeCall<String>, val resources: Map<KubeResource, Outcome>) {
        /** Cluster-level problems (context, sign-in, network) make per-resource results meaningless. */
        val blocking: KubeFailure? = (server as? KubeCall.Failed)?.failure?.takeIf {
            it.kind in setOf(KubeFailureKind.KUBECTL_MISSING, KubeFailureKind.CONTEXT_MISSING, KubeFailureKind.AUTH, KubeFailureKind.UNREACHABLE, KubeFailureKind.TIMEOUT)
        }

        /** Deployments, ReplicaSets and pods are required to show a workload; the rest are optional. */
        val usable: Boolean get() = blocking == null && REQUIRED.all { resources[it] is Outcome.Allowed }
    }

    val REQUIRED = listOf(KubeResource.DEPLOYMENTS, KubeResource.REPLICASETS, KubeResource.PODS)

    suspend fun check(cli: KubectlCli, scope: KubeScope): Report {
        val server = cli.serverVersion(scope.context)
        val failed = (server as? KubeCall.Failed)?.failure
        if (failed != null && failed.kind != KubeFailureKind.FORBIDDEN && failed.kind != KubeFailureKind.UNKNOWN) {
            return Report(scope, server, emptyMap())
        }
        val results = coroutineScope {
            KubeResource.entries.filterNot { it.byNameOnly }.map { r ->
                async {
                    r to when (val c = cli.get(scope, r)) {
                        is KubeCall.Ok -> Outcome.Allowed(c.value.getAsJsonArray("items")?.size() ?: 0)
                        is KubeCall.Failed -> Outcome.Failed(c.failure)
                    }
                }
            }.awaitAll().toMap()
        }
        return Report(scope, server, results)
    }
}
