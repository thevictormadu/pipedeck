package dev.pipedeck

import dev.pipedeck.application.workload.*
import dev.pipedeck.infrastructure.cli.CommandResult
import dev.pipedeck.infrastructure.cli.CommandRunner
import dev.pipedeck.infrastructure.cli.CommandSpec
import dev.pipedeck.infrastructure.cli.StreamEvent
import dev.pipedeck.infrastructure.kube.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.time.Duration
import java.time.Instant

class WorkloadBindingTest {
    private val scope = KubeScope("dev-eks", "team-a")
    private val kubectl = Files.createTempDirectory("kbin").resolve("kubectl").also { Files.createFile(it); it.toFile().setExecutable(true) }

    private class Runner(val answer: (List<String>) -> CommandResult) : CommandRunner {
        val calls = mutableListOf<List<String>>()
        override suspend fun run(spec: CommandSpec): CommandResult { calls += spec.args; return answer(spec.args) }
        override fun stream(spec: CommandSpec): Flow<StreamEvent> = emptyFlow()
    }

    private fun ok(out: String) = CommandResult.Exited(0, out.toByteArray(), "", Duration.ZERO)
    private fun err(stderr: String) = CommandResult.Exited(1, ByteArray(0), stderr, Duration.ZERO)

    private fun deployment(name: String = "web", selector: String = """{"matchLabels":{"app":"web"}}""", status: String = """{"readyReplicas":2}""") = """
        {"metadata":{"name":"$name","uid":"uid-1","annotations":{"deployment.kubernetes.io/revision":"7"}},
         "spec":{"replicas":3,"selector":$selector,"template":{"spec":{"containers":[{"name":"app"},{"name":"sidecar"}]}}},
         "status":$status}
    """.trimIndent()

    private fun cli(answer: (List<String>) -> CommandResult) = Runner(answer).let { it to KubectlCli(it) { kubectl.toString() } }

    @Test fun deploymentFactsComeFromTheDeploymentItself() {
        val f = DeploymentFacts.parse(com.google.gson.JsonParser.parseString(deployment()).asJsonObject)!!
        assertEquals(DeploymentFacts("web", "uid-1", 3, 2, listOf("app", "sidecar"), true, "7"), f)
        // readyReplicas is omitted by the API server when zero.
        assertEquals(0, DeploymentFacts.parse(com.google.gson.JsonParser.parseString(deployment(status = "{}")).asJsonObject)!!.ready)
    }

    @Test fun verificationReadsOnlyTheChosenWorkloadAndRequiredAccess() = runBlocking {
        val (runner, c) = cli { args ->
            when {
                "deployments" in args && "web" in args -> ok(deployment())
                "events" in args -> err("Error from server (Forbidden): events is forbidden")
                else -> ok("""{"items":[]}""")
            }
        }
        val v = WorkloadVerifier.verify(c, scope, "web") as Verification.Verified
        assertEquals("uid-1", v.facts.uid)
        assertEquals(KubeFailureKind.FORBIDDEN, v.optional[KubeResource.EVENTS]?.kind)
        assertNull(v.optional[KubeResource.PODS])
        assertEquals(listOf("get", "deployments", "web", "-o", "json"), runner.calls.first().drop(5))
        assertTrue(runner.calls.all { it.take(4) == listOf("--context", "dev-eks", "--namespace", "team-a") })

        val (_, noPods) = cli { args -> if ("pods" in args) err("Error from server (Forbidden): pods is forbidden") else if ("web" in args) ok(deployment()) else ok("""{"items":[]}""") }
        val p = WorkloadVerifier.verify(noPods, scope, "web") as Verification.Problem
        assertEquals(KubeFailureKind.FORBIDDEN, p.failure.kind)
        assertTrue(p.failure.message.contains("Pods"))

        val (_, missing) = cli { err("Error from server (NotFound): deployments.apps \"web\" not found") }
        val m = WorkloadVerifier.verify(missing, scope, "web") as Verification.Problem
        assertEquals("No Deployment \"web\" in team-a on dev-eks", m.failure.message)

        val (_, bare) = cli { ok(deployment(selector = "{}")) }
        assertEquals(KubeFailureKind.UNSUPPORTED, (WorkloadVerifier.verify(bare, scope, "web") as Verification.Problem).failure.kind)

        val (none, flag) = cli { ok("{}") }
        assertTrue(WorkloadVerifier.verify(flag, scope, "--all-namespaces") is Verification.Problem)
        assertTrue(none.calls.isEmpty())

        val (_, list) = cli { ok("""{"items":[{"metadata":{"name":"worker"}},{"metadata":{"name":"api"}}]}""") }
        assertEquals(KubeCall.Ok(listOf("api", "worker")), WorkloadVerifier.deployments(list, scope))
    }

    private fun binding(id: String = "1", group: String = "fly|s|t|app", name: String = "web", job: String? = "deploy") =
        WorkloadBinding(id, group, job, "dev", "dev-eks", "team-a", name, "app", "uid-1", Instant.ofEpochMilli(1_000))

    @Test fun bindingsPersistAndDuplicatesAreRefused() {
        val b = binding()
        assertEquals(listOf(b), WorkloadBindingStore.read(listOf(WorkloadBindingStore.write(b))))
        val noJob = binding(job = null).copy(container = null, uid = null, verifiedAt = null)
        assertEquals(listOf(noJob), WorkloadBindingStore.read(listOf(WorkloadBindingStore.write(noJob))))
        // Hand-edited or corrupt entries are dropped, never used as a scope.
        val bad = WorkloadBindingStore.write(b).apply { namespace = "Team A" }
        val flagName = WorkloadBindingStore.write(b).apply { name = "-A" }
        assertTrue(WorkloadBindingStore.read(listOf(bad, flagName)).isEmpty())

        val one = WorkloadBindingStore.upsert(emptyList(), b).getOrThrow()
        assertTrue(WorkloadBindingStore.upsert(one, binding(id = "2", job = null)).isFailure)
        assertEquals(2, WorkloadBindingStore.upsert(one, binding(id = "2", name = "worker")).getOrThrow().size)
        assertEquals(2, WorkloadBindingStore.upsert(one, binding(id = "2", group = "fly|s|t|other")).getOrThrow().size)
        val edited = WorkloadBindingStore.upsert(one, b.copy(environment = "staging")).getOrThrow()
        assertEquals(listOf("staging"), edited.map { it.environment })
        assertTrue(WorkloadBindingStore.upsert(one, b.copy(environment = " ".trim())).isFailure)
    }
}
