package dev.pipedeck

import com.google.gson.JsonParser
import dev.pipedeck.application.workload.*
import dev.pipedeck.infrastructure.cli.CommandResult
import dev.pipedeck.infrastructure.cli.CommandRunner
import dev.pipedeck.infrastructure.cli.CommandSpec
import dev.pipedeck.infrastructure.cli.StreamEvent
import dev.pipedeck.infrastructure.kube.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.time.Duration
import java.time.Instant

/** PD-062 status model on synthetic Deployment/ReplicaSet/Pod JSON (shapes as captured from kubectl 1.36). */
class WorkloadStatusTest {
    private val now = Instant.parse("2026-12-17T12:00:00Z")
    private val binding = WorkloadBinding("b1", "fly|s|t|p", null, "dev", "dev-eks", "team-a", "web", null, "dep-uid", now)

    // ---- synthetic objects ---------------------------------------------------------------------------------------

    private fun deployment(
        replicas: Int = 3, ready: Int = 3, updated: Int = replicas, available: Int = ready,
        generation: Int = 4, observed: Int = 4, revision: String = "7", uid: String = "dep-uid",
        conditions: String = """[{"type":"Available","status":"True"},{"type":"Progressing","status":"True","reason":"NewReplicaSetAvailable"}]""",
    ) = """{"metadata":{"name":"web","uid":"$uid","generation":$generation,"annotations":{"deployment.kubernetes.io/revision":"$revision"}},
        "spec":{"replicas":$replicas,"selector":{"matchLabels":{"app":"web"}},
          "template":{"metadata":{"labels":{"app":"web","tier":"api"}},"spec":{"containers":[{"name":"app","image":"registry.example.test/team/web:1.4.2"}]}}},
        "status":{"observedGeneration":$observed,"updatedReplicas":$updated${if (ready > 0) ""","readyReplicas":$ready""" else ""},"availableReplicas":$available,
          "conditions":$conditions}}"""

    private fun rs(name: String, revision: String, replicas: Int, owner: String = "dep-uid") =
        """{"metadata":{"name":"$name","uid":"$name-uid","annotations":{"deployment.kubernetes.io/revision":"$revision"},
           "ownerReferences":[{"kind":"Deployment","name":"web","uid":"$owner","controller":true}]},
           "spec":{"replicas":$replicas},"status":{"readyReplicas":$replicas}}"""

    private fun pod(
        name: String, rs: String, ready: Boolean = true, state: String = """{"running":{"startedAt":"2026-12-17T11:00:00Z"}}""",
        restarts: Int = 0, labels: String = """{"app":"web","pod-template-hash":"h"}""", phase: String = "Running", extra: String = "",
    ) = """{"metadata":{"name":"$name","uid":"$name-uid","labels":$labels,"creationTimestamp":"2026-12-17T11:00:00Z"$extra,
           "ownerReferences":[{"kind":"ReplicaSet","name":"$rs","uid":"$rs-uid","controller":true}]},
           "spec":{"containers":[{"name":"app","image":"registry.example.test/team/web:1.4.2"}]},
           "status":{"phase":"$phase","containerStatuses":[{"name":"app","ready":$ready,"restartCount":$restarts,"state":$state,
             "imageID":"registry.example.test/team/web@sha256:0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"}]}}"""

    private fun list(vararg items: String) = """{"items":[${items.joinToString(",")}]}"""
    private fun json(s: String) = JsonParser.parseString(s).asJsonObject

    private fun snapshot(d: String, sets: List<String>, pods: List<String>?, b: WorkloadBinding = binding): WorkloadSnapshot {
        val dep = KubeParse.deployment(json(d))!!
        val rsList = KubeParse.replicaSets(json(list(*sets.toTypedArray())))
        return WorkloadSnapshot(b, now, dep, rsList, pods?.let { WorkloadRules.pods(dep, rsList, KubeParse.pods(json(list(*it.toTypedArray())))) })
    }

    // ---- health ---------------------------------------------------------------------------------------------------

    @Test fun allReplicasReadyOnTheCurrentRevisionIsReady() {
        val s = snapshot(deployment(), listOf(rs("web-new", "7", 3), rs("web-old", "6", 0)), listOf(pod("web-new-a", "web-new"), pod("web-new-b", "web-new"), pod("web-new-c", "web-new")))
        assertEquals(WorkloadHealth.READY, s.health)
        assertEquals("3/3 ready", WorkloadRules.summary(s))
        assertTrue(s.pods!!.all { it.current })
        assertEquals("web-new", s.currentReplicaSet?.name)
        assertEquals(mapOf("app" to setOf("sha256:0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef")), WorkloadRules.digests(s))
    }

    @Test fun rollingUpdateIsProgressingAndOldPodsAreFlagged() {
        val s = snapshot(
            deployment(updated = 1, ready = 3, revision = "8", conditions = """[{"type":"Available","status":"True"},{"type":"Progressing","status":"True","reason":"ReplicaSetUpdated"}]"""),
            listOf(rs("web-new", "8", 1), rs("web-old", "7", 2)),
            listOf(pod("web-new-a", "web-new"), pod("web-old-a", "web-old"), pod("web-old-b", "web-old")),
        )
        assertEquals(WorkloadHealth.PROGRESSING, s.health)
        assertEquals("3/3 ready · rolling out (1/3 updated)", WorkloadRules.summary(s))
        assertEquals(listOf("web-new-a"), s.pods!!.filter { it.current }.map { it.name })
        assertEquals(2, s.oldPods)
    }

    @Test fun twoOfThreeReadyWithoutARolloutIsDegraded() {
        val s = snapshot(deployment(ready = 2, available = 2), listOf(rs("web-new", "7", 3)),
            listOf(pod("web-new-a", "web-new"), pod("web-new-b", "web-new"), pod("web-new-c", "web-new", ready = false)))
        assertEquals(WorkloadHealth.DEGRADED, s.health)
        assertTrue(WorkloadRules.summary(s).startsWith("2/3 ready"))
    }

    @Test fun crashLoopAndImagePullErrorsAreDegradedWithTheReportedReason() {
        val crash = snapshot(deployment(ready = 2), listOf(rs("web-new", "7", 3)), listOf(
            pod("web-new-a", "web-new"), pod("web-new-b", "web-new"),
            pod("web-new-c", "web-new", ready = false, restarts = 5, state = """{"waiting":{"reason":"CrashLoopBackOff","message":"back-off 5m0s"}}"""),
        ))
        assertEquals(WorkloadHealth.DEGRADED, crash.health)
        assertEquals("2/3 ready · CrashLoopBackOff", WorkloadRules.summary(crash))
        assertEquals(5, crash.pods!!.single { it.name == "web-new-c" }.restarts)

        val pull = snapshot(deployment(updated = 1, ready = 3), listOf(rs("web-new", "7", 1), rs("web-old", "6", 3)), listOf(
            pod("web-new-a", "web-new", ready = false, phase = "Pending", state = """{"waiting":{"reason":"ImagePullBackOff"}}"""),
            pod("web-old-a", "web-old"), pod("web-old-b", "web-old"), pod("web-old-c", "web-old"),
        ))
        assertEquals(WorkloadHealth.DEGRADED, pull.health)
        assertEquals("ImagePullBackOff", pull.pods!!.single { it.current }.reason)
    }

    @Test fun oldRevisionProblemsDoNotDegradeTheCurrentRevision() {
        val s = snapshot(deployment(), listOf(rs("web-new", "7", 3), rs("web-old", "6", 0)), listOf(
            pod("web-new-a", "web-new"), pod("web-new-b", "web-new"), pod("web-new-c", "web-new"),
            pod("web-old-a", "web-old", ready = false, state = """{"waiting":{"reason":"CrashLoopBackOff"}}""", extra = ""","deletionTimestamp":"2026-12-17T11:59:00Z""""),
        ))
        assertEquals(WorkloadHealth.READY, s.health)
        assertEquals("Terminating", s.pods!!.single { !it.current }.reason)
    }

    @Test fun progressDeadlineExceededIsDegraded() {
        val s = snapshot(
            deployment(updated = 1, ready = 2, conditions = """[{"type":"Progressing","status":"False","reason":"ProgressDeadlineExceeded","message":"ReplicaSet web-new has timed out progressing."}]"""),
            listOf(rs("web-new", "7", 1)), listOf(),
        )
        assertEquals(WorkloadHealth.DEGRADED, s.health)
        assertTrue("rollout deadline exceeded" in WorkloadRules.summary(s))
    }

    @Test fun zeroReplicasIsScaledDownNeverReady() {
        val s = snapshot(deployment(replicas = 0, ready = 0, available = 0), listOf(rs("web-new", "7", 0)), listOf())
        assertEquals(WorkloadHealth.SCALED_DOWN, s.health)
        // Still terminating pods while scaling to zero: not scaled down yet.
        val scaling = snapshot(deployment(replicas = 0, ready = 1, available = 1), listOf(rs("web-new", "7", 0)), listOf(pod("web-new-a", "web-new")))
        assertEquals(WorkloadHealth.PROGRESSING, scaling.health)
    }

    @Test fun changeNotYetObservedByTheControllerIsProgressing() {
        val s = snapshot(deployment(generation = 5, observed = 4), listOf(rs("web-new", "7", 3)), listOf(pod("a", "web-new"), pod("b", "web-new"), pod("c", "web-new")))
        assertEquals(WorkloadHealth.PROGRESSING, s.health)
        assertTrue("not yet picked up" in WorkloadRules.summary(s))
    }

    @Test fun withoutPodsReadableHealthComesFromTheDeploymentOnly() {
        assertEquals(WorkloadHealth.READY, snapshot(deployment(), listOf(rs("web-new", "7", 3)), null).health)
        assertEquals(WorkloadHealth.DEGRADED, snapshot(deployment(ready = 1, available = 1), listOf(rs("web-new", "7", 3)), null).health)
        assertEquals(WorkloadHealth.UNKNOWN, WorkloadSnapshot(binding, now, failure = KubeFailure(KubeFailureKind.FORBIDDEN, "no")).health)
    }

    // ---- relationships ---------------------------------------------------------------------------------------------

    @Test fun podsBelongOnlyThroughReplicaSetOwnershipNotNamesOrLabelsAlone() {
        val s = snapshot(deployment(), listOf(rs("web-new", "7", 3), rs("web-other", "1", 1, owner = "someone-else")), listOf(
            pod("web-new-a", "web-new"),
            // Same labels and name prefix, but owned by another Deployment's ReplicaSet.
            pod("web-new-impostor", "web-other"),
            // Owned by our ReplicaSet but labels no longer match the selector (orphaned by relabelling).
            pod("web-new-relabelled", "web-new", labels = """{"app":"debug"}"""),
        ))
        assertEquals(listOf("web-new-a"), s.pods!!.map { it.name })
    }

    @Test fun recreatedDeploymentIsDetectedByUid() {
        assertTrue(snapshot(deployment(uid = "new-uid"), listOf(), listOf()).recreated)
        assertFalse(snapshot(deployment(), listOf(), listOf()).recreated)
    }

    @Test fun routesMatchThroughServicesSelectingThePodTemplateAndLeasesByHolderPod() {
        val dep = KubeParse.deployment(json(deployment()))!!
        val services = KubeParse.services(json(list(
            """{"metadata":{"name":"web-svc"},"spec":{"selector":{"app":"web"}}}""",
            """{"metadata":{"name":"other-svc"},"spec":{"selector":{"app":"other"}}}""",
            """{"metadata":{"name":"external"},"spec":{}}""",
        )))
        val routes = KubeParse.routes(json(list(
            """{"metadata":{"name":"web-route"},"spec":{"hostnames":["web.dev.example.test"],"rules":[{"backendRefs":[{"name":"web-svc","port":80},{"name":"external"}]}]}}""",
            """{"metadata":{"name":"other-route"},"spec":{"rules":[{"backendRefs":[{"name":"other-svc"}]}]}}""",
            """{"metadata":{"name":"cross-ns"},"spec":{"rules":[{"backendRefs":[{"name":"web-svc","namespace":"elsewhere"}]}]}}""",
        )), "team-a")
        assertEquals(listOf(RouteInfo("web-route", listOf("web.dev.example.test"), listOf("web-svc"))), WorkloadRules.routes(dep, services, routes))

        val pods = KubeParse.pods(json(list(pod("web-new-a", "web-new"))))
        val leases = KubeParse.leases(json(list(
            """{"metadata":{"name":"web-leader"},"spec":{"holderIdentity":"web-new-a_7f3c","renewTime":"2026-12-17T11:59:50.000000Z"}}""",
            """{"metadata":{"name":"lookalike"},"spec":{"holderIdentity":"web-new-ab"}}""",
            """{"metadata":{"name":"free"},"spec":{}}""",
        )))
        assertEquals(listOf("web-leader"), WorkloadRules.leases(pods, leases).map { it.name })
        assertEquals("a pod-held lease is leader election, not an environment lock", listOf("free", "lookalike"),
            EnvLocks.locks(leases, setOf("web-leader", "lookalike", "free"), pods).map { it.name }.sorted())
    }

    @Test fun routeStatusPathsAndGatewaysAndLeaseRenewalAreRead() {
        val r = KubeParse.routes(json(list(
            """{"metadata":{"name":"ok"},"spec":{"parentRefs":[{"name":"public-gw"}],"hostnames":["web.example.test"],
               "rules":[{"matches":[{"path":{"type":"PathPrefix","value":"/api"}},{"path":{"type":"Exact","value":"/health"}}],"backendRefs":[{"name":"web-svc"}]}]},
               "status":{"parents":[{"parentRef":{"name":"public-gw"},"conditions":[{"type":"Accepted","status":"True"},{"type":"ResolvedRefs","status":"True"}]}]}}""",
            """{"metadata":{"name":"bad"},"spec":{"rules":[{"backendRefs":[{"name":"web-svc"}]}]},
               "status":{"parents":[{"conditions":[{"type":"Accepted","status":"True"},{"type":"ResolvedRefs","status":"False","reason":"BackendNotFound","message":"Service web-svc2 not found"}]}]}}""",
        )), "team-a")
        assertEquals(listOf("/api/*", "/health"), r[0].paths)
        assertEquals(listOf("public-gw"), r[0].gateways)
        assertEquals(true to true, r[0].accepted to r[0].resolved)
        assertNull(r[0].problem)
        assertEquals(false, r[1].resolved)
        assertEquals("ResolvedRefs: BackendNotFound — Service web-svc2 not found", r[1].problem)

        val raw = KubeParse.leases(json(list("""{"metadata":{"name":"l"},"spec":{"holderIdentity":"web-new-a","leaseDurationSeconds":15,"renewTime":"2026-12-17T11:59:30.000000Z"}}""")))
        val lease = WorkloadRules.leases(KubeParse.pods(json(list(pod("web-new-a", "web-new")))), raw).single()
        assertEquals(15, lease.durationSeconds)
        assertFalse(lease.overdue(Instant.parse("2026-12-17T11:59:40Z")))
        assertTrue(lease.overdue(now))
    }

    @Test fun referencedConfigMapsComeFromEnvEnvFromAndVolumesOnly() {
        val spec = json("""{"initContainers":[{"name":"init","envFrom":[{"configMapRef":{"name":"boot"}}]}],
            "containers":[{"name":"app","envFrom":[{"configMapRef":{"name":"app-config"}},{"secretRef":{"name":"creds"}}],
              "env":[{"name":"LOG_LEVEL","valueFrom":{"configMapKeyRef":{"name":"app-config","key":"level"}}},
                     {"name":"FLAG","valueFrom":{"configMapKeyRef":{"name":"flags","key":"f","optional":true}}},
                     {"name":"PW","valueFrom":{"secretKeyRef":{"name":"creds","key":"pw"}}},{"name":"PLAIN","value":"x"}]}],
            "volumes":[{"name":"cfg","configMap":{"name":"files"}},{"name":"all","projected":{"sources":[{"configMap":{"name":"app-config"}},{"secret":{"name":"creds"}}]}},
                       {"name":"bad","configMap":{"name":"--all"}}]}""")
        val refs = KubeParse.configMapRefs(spec)
        assertEquals(listOf("boot", "app-config", "flags", "files"), refs.map { it.name })
        assertEquals(listOf("envFrom app", "env app: LOG_LEVEL", "volume all"), refs[1].usages)
        assertTrue(refs.single { it.name == "flags" }.optional)
        assertFalse(refs.single { it.name == "app-config" }.optional)
        assertEquals(emptyList<ConfigMapRef>(), KubeParse.deployment(json(deployment()))!!.configMaps)

        val secrets = KubeParse.configMapRefs(json(spec.toString().replace("\"volumes\":[", "\"imagePullSecrets\":[{\"name\":\"pull\"}],\"volumes\":[{\"name\":\"tls\",\"secret\":{\"secretName\":\"tls-cert\",\"optional\":true}},")), secret = true)
        assertEquals("pull secrets are not app secrets", listOf("creds", "tls-cert"), secrets.map { it.name })
        assertEquals(listOf("envFrom app", "env app: PW", "volume all"), secrets[0].usages)
        assertTrue(secrets.all { it.secret })
        assertTrue(secrets.single { it.name == "tls-cert" }.optional)
    }

    @Test fun secretsAreReadByNameDecodedAndNonTextShownBySizeOnly() = runBlocking {
        val (runner, _) = monitor { a ->
            if ("creds" in a) ok("""{"metadata":{"name":"creds","resourceVersion":"7"},"type":"Opaque",
                "data":{"password":"czNjcjN0","config.json":"eyJhIjogMX0K","key.der":"AAECAw=="}}""")
            else err("Error from server (NotFound): secrets \"gone\" not found")
        }
        val cli = KubectlCli(runner) { kubectl.toString() }
        val s = (WorkloadConfigMaps.load(cli, binding.scope, "creds", secret = true) as KubeCall.Ok).value
        assertEquals(listOf("--context", "dev-eks", "--namespace", "team-a", KubectlCli.TIMEOUT_FLAG, "get", "secrets", "creds", "-o", "json"), runner.calls.single())
        assertEquals(mapOf("config.json" to "{\"a\": 1}\n", "password" to "s3cr3t"), s.data)
        assertEquals(mapOf("key.der" to 4), s.binary)
        val text = WorkloadConfigMaps.render(s, binding.scope, now, listOf("envFrom app"))
        assertTrue(text, text.startsWith("# Secret creds · team-a · dev-eks\n"))
        assertTrue(text, text.contains("# Type Opaque\n# Decoded secret values"))
        assertTrue(text, text.contains("  password: \"s3cr3t\"\n"))
        assertTrue(text, text.contains("  key.der: \"<4 bytes>\"\n"))
        assertFalse(text.contains("AAECAw") || text.contains("czNjcjN0"))
        val gone = WorkloadConfigMaps.load(cli, binding.scope, "gone", secret = true) as KubeCall.Failed
        assertEquals("Secret gone does not exist in team-a", gone.failure.message)
    }

    @Test fun configMapsAreReadByNameAndRenderedAsExactReadOnlyYaml() = runBlocking {
        val (runner, _) = monitor { a ->
            if ("app-config" in a) ok("""{"metadata":{"name":"app-config","resourceVersion":"42"},"immutable":true,
                "data":{"level":"info","application.yaml":"server:\n  port: 8080\n","script.sh":"echo a\necho b","odd key":"a\"b","indented":"  x\ny\n","blank":"a\n\n"},
                "binaryData":{"cert.der":"AAECAw=="}}""")
            else err("Error from server (NotFound): configmaps \"gone\" not found")
        }
        val cli = KubectlCli(runner) { kubectl.toString() }
        val cm = (WorkloadConfigMaps.load(cli, binding.scope, "app-config") as KubeCall.Ok).value
        assertEquals(listOf("--context", "dev-eks", "--namespace", "team-a", KubectlCli.TIMEOUT_FLAG, "get", "configmaps", "app-config", "-o", "json"), runner.calls.single())
        assertEquals(mapOf("cert.der" to 4), cm.binary)
        val text = WorkloadConfigMaps.render(cm, binding.scope, now, listOf("envFrom app"))
        assertTrue(text, text.startsWith("# ConfigMap app-config · team-a · dev-eks\n# Read-only copy read 2026-12-17T12:00:00Z (resourceVersion 42) · immutable."))
        assertTrue(text, text.contains("# Used by the Deployment as: envFrom app\n"))
        assertTrue(text, text.contains("  application.yaml: |\n    server:\n      port: 8080\n"))
        assertTrue(text, text.contains("  blank: |+\n    a\n\n"))
        assertTrue(text, text.contains("  indented: |2\n      x\n    y\n"))
        assertTrue(text, text.contains("  level: \"info\"\n"))
        assertTrue(text, text.contains("  \"odd key\": \"a\\\"b\"\n"))
        assertTrue(text, text.contains("  script.sh: |-\n    echo a\n    echo b\n"))
        assertTrue(text, text.contains("binaryData:  # contents not shown\n  cert.der: \"<4 bytes>\"\n"))
        assertFalse("never base64 contents", text.contains("AAECAw"))

        val gone = WorkloadConfigMaps.load(cli, binding.scope, "gone") as KubeCall.Failed
        assertEquals("ConfigMap gone does not exist in team-a", gone.failure.message)
        assertTrue(WorkloadConfigMaps.load(cli, binding.scope, "--all-namespaces") is KubeCall.Failed)
        assertEquals(2, runner.calls.size)
    }

    // ---- fetching through kubectl ----------------------------------------------------------------------------------

    private val kubectl = Files.createTempDirectory("kbin").resolve("kubectl").also { Files.createFile(it); it.toFile().setExecutable(true) }

    private class Runner(val answer: (List<String>) -> CommandResult) : CommandRunner {
        val calls = java.util.Collections.synchronizedList(mutableListOf<List<String>>())
        override suspend fun run(spec: CommandSpec): CommandResult { calls += spec.args; return answer(spec.args) }
        override fun stream(spec: CommandSpec): Flow<StreamEvent> = emptyFlow()
    }

    private fun ok(out: String) = CommandResult.Exited(0, out.toByteArray(), "", Duration.ZERO)
    private fun err(stderr: String) = CommandResult.Exited(1, ByteArray(0), stderr, Duration.ZERO)

    private var clock = now

    private fun monitor(answer: (List<String>) -> CommandResult): Pair<Runner, WorkloadMonitor> {
        val runner = Runner(answer)
        val cli = KubectlCli(runner) { kubectl.toString() }
        return runner to WorkloadMonitor(CoroutineScope(Dispatchers.Unconfined), { cli }, {}, { clock })
    }

    @Test fun fetchNarrowsToTheSelectorAndReportsForbiddenPodsWithoutGuessing() = runBlocking {
        val (runner, m) = monitor { a ->
            when {
                "deployments" in a -> ok(deployment())
                "replicasets" in a -> ok(list(rs("web-new", "7", 3)))
                "pods" in a -> err("Error from server (Forbidden): pods is forbidden: User \"dev\" cannot list resource \"pods\"")
                "httproutes.gateway.networking.k8s.io" in a -> err("error: the server doesn't have a resource type \"httproutes\"")
                else -> ok(list())
            }
        }
        val s = m.fetch(binding)
        assertNull(s.pods)
        assertEquals(KubeFailureKind.FORBIDDEN, s.unavailable[KubeResource.PODS]?.kind)
        assertEquals(WorkloadHealth.READY, s.health)
        assertTrue(runner.calls.any { "pods" in it && "--selector=app=web" in it })
        assertTrue(runner.calls.all { KubeReadOnly.allows(it) })
        // A missing resource type is not reported as a problem, and is not asked for again once optional data expires.
        assertFalse(KubeResource.HTTPROUTES in s.unavailable)
        val routes = { runner.calls.count { "httproutes.gateway.networking.k8s.io" in it } }
        val leases = { runner.calls.count { "leases.coordination.k8s.io" in it } }
        val (r0, l0) = routes() to leases()
        m.fetch(binding)
        assertEquals(l0, leases())
        clock = now.plus(WorkloadMonitor.OPTIONAL_TTL).plusSeconds(1)
        m.fetch(binding)
        assertEquals(r0, routes())
        assertEquals(l0 + 1, leases())
        Unit
    }

    @Test fun missingDeploymentIsAFailureNotAnEmptyWorkload() = runBlocking {
        val (_, m) = monitor { err("Error from server (NotFound): deployments.apps \"web\" not found") }
        val s = m.fetch(binding)
        assertEquals(KubeFailureKind.NOT_FOUND, s.failure?.kind)
        assertEquals("Deployment web no longer exists in team-a", s.failure?.message)
        assertEquals(WorkloadHealth.UNKNOWN, s.health)
    }

    @Test fun selectorArgumentsAreValidatedByTheAllowlist() {
        val base = listOf("--context", "c", "--namespace", "n", "get")
        assertTrue(KubeReadOnly.allows(base + listOf("pods", "--selector=app=web,app.kubernetes.io/name=web-1", "-o", "json")))
        listOf("app in (web)", "!app", "app!=web", "app=web;x", "=web", "app=web -o yaml").forEach {
            assertFalse(it, KubeReadOnly.allows(base + listOf("pods", "--selector=$it", "-o", "json")))
        }
        assertFalse(KubeReadOnly.allows(base + listOf("pods", "web-1", "--selector=app=web", "-o", "json")))
        assertNull(KubeScope.selector(emptyMap()))
    }

    // ---- PD-065 events ---------------------------------------------------------------------------------------------

    private fun event(uid: String, kind: String, name: String, objUid: String, reason: String, type: String = "Normal", last: String = "2026-12-17T11:50:00Z", count: Int = 1) =
        """{"metadata":{"name":"$name.$uid","uid":"$uid","creationTimestamp":"2026-12-17T11:00:00Z"},
           "involvedObject":{"kind":"$kind","name":"$name","uid":"$objUid"},"type":"$type","reason":"$reason","message":"m $reason",
           "count":$count,"firstTimestamp":"2026-12-17T11:00:00Z","lastTimestamp":"$last","source":{"component":"kubelet"}}"""

    @Test fun eventsMatchTheDeploymentItsReplicaSetsAndPodsByUidOnly() = runBlocking {
        val events = list(
            event("e1", "Deployment", "web", "dep-uid", "ScalingReplicaSet", last = "2026-12-17T11:40:00Z"),
            event("e2", "ReplicaSet", "web-new", "web-new-uid", "SuccessfulCreate"),
            event("e3", "Pod", "web-new-a", "web-new-a-uid", "BackOff", type = "Warning", count = 7, last = "2026-12-17T11:55:00Z"),
            event("e4", "Pod", "web-new-a", "old-incarnation-uid", "Killing"), // same name, recreated pod
            event("e5", "Pod", "web-newer-x", "other-uid", "Pulled"),           // name prefix only
            event("e6", "Deployment", "api", "api-uid", "ScalingReplicaSet"),   // same namespace, other workload
        )
        val runner = Runner { a ->
            when {
                "deployments" in a -> ok(deployment())
                "replicasets" in a -> ok(list(rs("web-new", "7", 3)))
                "pods" in a -> ok(list(pod("web-new-a", "web-new")))
                "events" in a -> ok(events)
                else -> ok(list())
            }
        }
        val cli = KubectlCli(runner) { kubectl.toString() }
        val r = WorkloadEvents.load(cli, EventScope.Deployment(binding), now)
        assertNull(r.failure)
        assertEquals(listOf("e1", "e2", "e3"), r.events.map { it.uid })
        val backOff = r.events.last()
        assertTrue(backOff.warning); assertEquals(7, backOff.count); assertEquals("kubelet", backOff.source)
        assertEquals(Instant.parse("2026-12-17T11:00:00Z"), backOff.firstSeen)
        runner.calls.forEach { assertTrue("$it", KubeReadOnly.allows(it)); assertFalse("-w" in it) }

        val pod = WorkloadEvents.load(cli, EventScope.Pod(binding, "web-new-a", "web-new-a-uid"), now)
        assertEquals(listOf("e3"), pod.events.map { it.uid })
        Unit
    }

    @Test fun forbiddenPodsMakeEventsPartialAndForbiddenEventsAreAFailure() = runBlocking {
        val forbidden = err("Error from server (Forbidden): pods is forbidden: User \"dev\" cannot list resource \"pods\"")
        var eventsAllowed = true
        val cli = KubectlCli(Runner { a ->
            when {
                "deployments" in a -> ok(deployment())
                "replicasets" in a -> ok(list(rs("web-new", "7", 3)))
                "pods" in a -> forbidden
                "events" in a -> if (eventsAllowed) ok(list(event("e1", "Deployment", "web", "dep-uid", "ScalingReplicaSet")))
                    else err("Error from server (Forbidden): events is forbidden: User \"dev\" cannot list resource \"events\"")
                else -> ok(list())
            }
        }) { kubectl.toString() }
        val r = WorkloadEvents.load(cli, EventScope.Deployment(binding), now)
        assertEquals(1, r.events.size)
        assertTrue(r.partial.single().startsWith("Pods"))

        eventsAllowed = false
        val f = WorkloadEvents.load(cli, EventScope.Deployment(binding), now)
        assertEquals(KubeFailureKind.FORBIDDEN, f.failure?.kind)
        assertTrue(f.events.isEmpty())
        Unit
    }
}
