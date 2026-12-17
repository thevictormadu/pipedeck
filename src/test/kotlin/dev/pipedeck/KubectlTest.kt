package dev.pipedeck

import dev.pipedeck.infrastructure.cli.CommandResult
import dev.pipedeck.infrastructure.cli.CommandRunner
import dev.pipedeck.infrastructure.cli.CommandSpec
import dev.pipedeck.infrastructure.cli.StreamEvent
import dev.pipedeck.infrastructure.kube.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.toList
import dev.pipedeck.domain.ports.LogEvent
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.Duration

class KubectlTest {
    private val scope = KubeScope("dev-eks", "team-a")

    private class FakeRunner(val streamed: List<StreamEvent> = emptyList(), val answer: (List<String>) -> CommandResult) : CommandRunner {
        val calls = mutableListOf<CommandSpec>()
        override suspend fun run(spec: CommandSpec): CommandResult { synchronized(calls) { calls += spec }; return answer(spec.args) }
        override fun stream(spec: CommandSpec): Flow<StreamEvent> { synchronized(calls) { calls += spec }; return streamed.asFlow() }
    }

    private fun ok(out: String) = CommandResult.Exited(0, out.toByteArray(), "", Duration.ZERO)
    private fun err(stderr: String) = CommandResult.Exited(1, ByteArray(0), stderr, Duration.ZERO)
    private val fakeKubectl = Files.createTempDirectory("kbin").resolve("kubectl").also { Files.createFile(it); it.toFile().setExecutable(true) }

    @Test fun onlyScopedReadOnlyCommandsAreAllowed() = runBlocking {
        val s = listOf("--context", "dev-eks", "--namespace", "team-a", KubectlCli.TIMEOUT_FLAG)
        for (args in listOf(
            s + listOf("get", "secrets", "-o", "json"), s + listOf("get", "configmaps", "-o", "json"),
            s + listOf("delete", "pod", "p"), s + listOf("exec", "p", "--", "sh"), s + listOf("apply", "-f", "x.yaml"),
            s + listOf("scale", "deployment", "d", "--replicas=0"), s + listOf("rollout", "restart", "deployment/d"),
            s + listOf("port-forward", "p", "8080"), s + listOf("get", "pods", "-A", "-o", "json"),
            s + listOf("get", "pods", "-o", "yaml"), s + listOf("get", "pods", "--all-namespaces", "-o", "json"),
            s + listOf("get", "pods", "-w", "-o", "json"), s + listOf("logs", "p", "-f", "--since=1h"),
            s + listOf("get", "pods", "--raw", "/api"),
            s + listOf("get", "configmaps", "--selector=app=web", "-o", "json"), // ConfigMaps only by name
            s + listOf("get", "secrets", "--selector=app=web", "-o", "json"), s + listOf("get", "secret", "creds", "-o", "json"),
            s + listOf("delete", "leases.coordination.k8s.io", "leader"),
            // All-pods logs: never --previous, always an explicit container and tail; prefix/concurrency only with a selector.
            s + listOf("logs", "--selector=app=web", "-c", "app", "--tail=300", "--previous", "--prefix", "--max-log-requests=5"),
            s + listOf("logs", "--selector=app=web", "--tail=300", "--follow", "--prefix"),
            s + listOf("logs", "--selector=app=web", "-c", "app", "--follow", "--prefix"),
            s + listOf("logs", "--selector=app in (web)", "-c", "app", "--tail=300", "--prefix"),
            s + listOf("logs", "--selector=app=web", "-c", "app", "--tail=300", "--max-log-requests=500"),
            s + listOf("logs", "--selector=app=web", "-c", "app", "--tail=300", "--all-containers"),
            s + listOf("logs", "web-7d9-abc", "-c", "app", "--tail=200", "--prefix"),
            listOf("get", "pods", "-o", "json"), // no explicit scope
            listOf("--context", "dev-eks", "get", "pods", "-o", "json"), // no namespace
            listOf("config", "use-context", "dev-eks"), listOf("config", "set-context", "--current", "--namespace=x"),
            listOf("config", "view", "--raw"), listOf("--context", "-x", "--namespace", "a", "get", "pods", "-o", "json"),
            listOf("--context", "dev-eks", "--namespace", "Bad_NS", "get", "pods", "-o", "json"),
            listOf("--kubeconfig", "/tmp/k", "config", "get-contexts", "-o", "name"), emptyList(),
        )) assertFalse("$args", KubeReadOnly.allows(args))

        for (args in listOf(
            listOf("version", "--client", "-o", "json"), listOf("config", "get-contexts", "-o", "name"),
            listOf("--context", "arn:aws:eks:eu-west-1:1:cluster/x", KubectlCli.TIMEOUT_FLAG, "version", "-o", "json"),
            s + listOf("get", "deployments", "-o", "json"), s + listOf("get", "deployments", "web", "-o", "json"),
            s + listOf("get", "leases.coordination.k8s.io", "-o", "json"), s + listOf("get", "configmaps", "app-config", "-o", "json"),
            s + listOf("get", "secrets", "creds", "-o", "json"),
            s + listOf("logs", "web-7d9-abc", "-c", "app", "--tail=200", "--follow"), s + listOf("logs", "web-7d9-abc", "-c", "app", "--previous"),
            s + listOf("logs", "--selector=app.kubernetes.io/name=web", "-c", "app", "--tail=300", "--follow", "--prefix", "--max-log-requests=20"),
        )) assertTrue("$args", KubeReadOnly.allows(args))

        // A name that looks like a flag is refused before any process starts.
        val runner = FakeRunner { ok("{}") }
        val cli = KubectlCli(runner) { fakeKubectl.toString() }
        val r = cli.get(scope, KubeResource.PODS, "--all-namespaces")
        assertTrue(r is KubeCall.Failed && r.failure.kind == KubeFailureKind.REJECTED)
        assertTrue(runner.calls.isEmpty())
        assertNull(KubeScope.of("dev-eks", "Team_A"))
        assertNull(KubeScope.of("--kubeconfig=/x", "team-a"))
    }

    @Test fun everyClusterCommandNamesContextAndNamespaceAndFindsSignInPlugins() = runBlocking {
        val runner = FakeRunner { args ->
            when {
                "version" in args -> ok("""{"serverVersion":{"gitVersion":"v1.36.5"}}""")
                else -> ok("""{"items":[{},{}]}""")
            }
        }
        val cli = KubectlCli(runner) { fakeKubectl.toString() }
        val report = KubeAccess.check(cli, scope)
        assertTrue(report.usable)
        assertEquals(KubeAccess.Outcome.Allowed(2), report.resources[KubeResource.PODS])
        val gets = runner.calls.filter { "get" in it.args }
        assertEquals("ConfigMaps are never listed", KubeResource.entries.count { !it.byNameOnly }, gets.size)
        for (c in gets) assertEquals(listOf("--context", "dev-eks", "--namespace", "team-a"), c.args.take(4))
        val path = runner.calls.first().env.getValue("PATH").split(File.pathSeparator)
        assertEquals(fakeKubectl.parent.toString(), path.first())
        assertTrue("/opt/homebrew/bin" in path)
    }

    @Test fun realKubectlMessagesAreClassified() {
        fun kind(stderr: String) = KubeErrors.classifyText(stderr, scope).kind
        assertEquals(KubeFailureKind.CONTEXT_MISSING, kind("error: context \"no-such-ctx\" does not exist"))
        assertEquals(KubeFailureKind.NOT_FOUND, kind("Error from server (NotFound): deployments.apps \"web\" not found"))
        assertEquals(KubeFailureKind.UNSUPPORTED, kind("error: the server doesn't have a resource type \"httproutes\""))
        assertEquals(KubeFailureKind.NO_PREVIOUS, kind("Error from server (BadRequest): previous terminated container \"app\" in pod \"web-1\" not found"))
        val forbidden = KubeErrors.classifyText("Error from server (Forbidden): events is forbidden: User \"u\" cannot list resource \"events\" in API group \"\" in the namespace \"team-a\"", scope)
        assertEquals(KubeFailureKind.FORBIDDEN, forbidden.kind)
        assertTrue(forbidden.message.startsWith("events is forbidden"))
        val klog = "E1217 15:35:47.417026   16884 memcache.go:265] \"Unhandled Error\" err=\"couldn't get current server API group list: Get \\\"https://127.0.0.1:9/api?timeout=5s\\\": dial tcp 127.0.0.1:9: connect: connection refused\""
        assertEquals(KubeFailureKind.UNREACHABLE, kind(klog))
        val plugin = KubeErrors.classifyText(
            "E1217 15:35:47.456431   16920 memcache.go:265] \"Unhandled Error\" err=<\n\tcouldn't get current server API group list: Get \"https://ABC.gr7.eu-west-1.eks.amazonaws.com/api?timeout=10s\": getting credentials: exec: executable kubelogin not found", scope,
        )
        assertEquals(KubeFailureKind.AUTH, plugin.kind)
        assertTrue("kubelogin" in plugin.message)
        assertEquals(KubeFailureKind.AUTH, kind("error: You must be logged in to the server (Unauthorized)"))
        assertEquals(KubeFailureKind.TIMEOUT, kind("Unable to connect to the server: context deadline exceeded (Client.Timeout exceeded)"))
    }

    @Test fun clusterProblemsStopTheAccessCheckEarly() = runBlocking {
        val runner = FakeRunner { args -> if ("version" in args) err("error: You must be logged in to the server (Unauthorized)") else ok("""{"items":[]}""") }
        val report = KubeAccess.check(KubectlCli(runner) { fakeKubectl.toString() }, scope)
        assertEquals(KubeFailureKind.AUTH, report.blocking?.kind)
        assertFalse(report.usable)
        assertEquals(1, runner.calls.size)

        val partial = FakeRunner { args ->
            when {
                "version" in args -> ok("""{"serverVersion":{"gitVersion":"v1.30.0"}}""")
                "events" in args -> err("Error from server (Forbidden): events is forbidden")
                "httproutes.gateway.networking.k8s.io" in args -> err("error: the server doesn't have a resource type \"httproutes\"")
                else -> ok("""{"items":[]}""")
            }
        }
        val r2 = KubeAccess.check(KubectlCli(partial) { fakeKubectl.toString() }, scope)
        assertTrue("optional resources may be missing", r2.usable)
        assertEquals(KubeFailureKind.FORBIDDEN, (r2.resources[KubeResource.EVENTS] as KubeAccess.Outcome.Failed).failure.kind)
        assertEquals(KubeFailureKind.UNSUPPORTED, (r2.resources[KubeResource.HTTPROUTES] as KubeAccess.Outcome.Failed).failure.kind)
    }

    @Test fun podLogsNameOnePodAndContainerAndFollowWithoutARequestTimeout() = runBlocking {
        val runner = FakeRunner(listOf(StreamEvent.Output("line 1\nline 2\n"), StreamEvent.Exited(0, ""))) { ok("") }
        val cli = KubectlCli(runner) { fakeKubectl.toString() }
        val live = cli.logs(scope, KubeLogRequest("web-7d9-abc", "app", previous = false, follow = true, tail = 1000, timestamps = true)).toList()
        assertEquals(listOf(LogEvent.Chunk("line 1\nline 2\n"), LogEvent.Completed), live)
        assertEquals(listOf("--context", "dev-eks", "--namespace", "team-a", "logs", "web-7d9-abc", "-c", "app", "--tail=1000", "--follow", "--timestamps"),
            runner.calls.last().args)

        cli.logs(scope, KubeLogRequest("web-7d9-abc", "app", previous = true, follow = false, tail = 1000)).toList()
        assertEquals(listOf("--context", "dev-eks", "--namespace", "team-a", KubectlCli.TIMEOUT_FLAG, "logs", "web-7d9-abc", "-c", "app", "--tail=1000", "--previous"),
            runner.calls.last().args)
        runner.calls.forEach { assertTrue("${it.args}", KubeReadOnly.allows(it.args)) }

        // A pod name that looks like a flag never starts a process.
        val before = runner.calls.size
        val bad = cli.logs(scope, KubeLogRequest("--all-containers", "app", previous = false, follow = true, tail = 10)).toList()
        assertTrue(bad.single() is LogEvent.Unavailable)
        assertEquals(before, runner.calls.size)
        assertThrows(IllegalArgumentException::class.java) { KubeLogRequest("p", "c", previous = true, follow = true, tail = 1) }
        Unit
    }

    @Test fun deploymentLogsFollowEveryPodBySelectorWithPrefixes() = runBlocking {
        val runner = FakeRunner(listOf(StreamEvent.Output("[pod/web-a/app] hi\n"), StreamEvent.Exited(0, ""))) { ok("") }
        val cli = KubectlCli(runner) { fakeKubectl.toString() }
        val r = KubeLogRequest("web", "app", previous = false, follow = true, tail = 300, selector = "app=web", maxRequests = 7)
        assertEquals(listOf(LogEvent.Chunk("[pod/web-a/app] hi\n"), LogEvent.Completed), cli.logs(scope, r).toList())
        assertEquals(listOf("--context", "dev-eks", "--namespace", "team-a", "logs", "--selector=app=web", "-c", "app", "--tail=300", "--follow",
            "--prefix", "--max-log-requests=7"), runner.calls.single().args)
        assertThrows(IllegalArgumentException::class.java) { r.copy(previous = true, follow = false) }
        val gone = KubectlCli(FakeRunner(listOf(StreamEvent.Exited(1, "Error from server (NotFound): pods \"web-a\" not found"))) { ok("") }) { fakeKubectl.toString() }
            .logs(scope, r).toList()
        assertTrue((gone.single() as LogEvent.Unavailable).reason.contains("Reconnect to read the current pods"))
    }

    @Test fun podLogEndingsAreExplainedAndNeverRetried() = runBlocking {
        fun run(vararg e: StreamEvent, previous: Boolean = false) = runBlocking {
            KubectlCli(FakeRunner(e.toList()) { ok("") }) { fakeKubectl.toString() }
                .logs(scope, KubeLogRequest("web-1", "app", previous = previous, follow = !previous, tail = 100)).toList()
        }
        val noPrev = run(StreamEvent.Exited(1, "Error from server (BadRequest): previous terminated container \"app\" in pod \"web-1\" not found"), previous = true)
        assertTrue((noPrev.single() as LogEvent.Unavailable).reason.contains("has not restarted"))

        val gone = run(StreamEvent.Exited(1, "Error from server (NotFound): pods \"web-1\" not found"))
        assertTrue((gone.single() as LogEvent.Unavailable).reason.contains("does not switch to a replacement pod"))

        // Output then an error: the shown lines stay, the stream is marked disconnected and not retried.
        val cut = run(StreamEvent.Output("a\n"), StreamEvent.Exited(1, "error: unexpected EOF"))
        val d = cut.last() as LogEvent.Disconnected
        assertFalse(d.retryable)
        Unit
    }

    @Test fun terminalCommandsAreScopedAndQuotedForTheShell() {
        val b = dev.pipedeck.application.workload.WorkloadBinding("b1", "fly|s|t|web", null, "dev",
            "arn:aws:eks:eu-west-1:1:cluster/x", "team-a", "web", null, "uid", java.time.Instant.EPOCH)
        val t = dev.pipedeck.application.workload.KubeTerminalCommands
        assertEquals("kubectl --context arn:aws:eks:eu-west-1:1:cluster/x -n team-a get deployment web -o wide", t.deployment("", b))
        assertEquals("'/opt/my tools/kubectl' --context arn:aws:eks:eu-west-1:1:cluster/x -n team-a exec -it web-7-a -c app -- sh",
            t.exec("/opt/my tools/kubectl", b, "web-7-a", "app"))
        assertEquals("'it'\\''s; rm -rf ~'", t.quote("it's; rm -rf ~"))
    }
}
