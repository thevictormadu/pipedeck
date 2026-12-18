package dev.pipedeck

import dev.pipedeck.domain.model.*
import dev.pipedeck.infrastructure.cli.CommandResult
import dev.pipedeck.infrastructure.concourse.ApiResult
import dev.pipedeck.infrastructure.concourse.ConcourseApi
import dev.pipedeck.infrastructure.concourse.FlyRc
import dev.pipedeck.infrastructure.concourse.FlyRcTarget
import dev.pipedeck.infrastructure.fly.FlyCiProvider
import dev.pipedeck.infrastructure.fly.FlyCli
import dev.pipedeck.infrastructure.fly.FlyConnection
import dev.pipedeck.infrastructure.fly.FlyJson
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.URI
import java.net.URLDecoder
import java.net.http.HttpClient
import java.net.http.HttpHeaders
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.time.Instant
import java.util.Optional
import javax.net.ssl.SSLSession

class ConcourseApiTest {
    private fun res(name: String) = javaClass.getResource("/concourse/$name")!!.readText()
    private val rc = FlyRc.parse(res("flyrc.yml"))

    private class FakeHttp(val answer: (HttpRequest) -> Pair<Int, String>) {
        val sent = mutableListOf<HttpRequest>()
        fun send(r: HttpRequest, @Suppress("UNUSED_PARAMETER") ssl: javax.net.ssl.SSLContext?): HttpResponse<InputStream> {
            sent += r
            val (status, body) = answer(r)
            return object : HttpResponse<InputStream> {
                override fun statusCode() = status
                override fun request() = r
                override fun previousResponse(): Optional<HttpResponse<InputStream>> = Optional.empty()
                override fun headers(): HttpHeaders = HttpHeaders.of(emptyMap()) { _, _ -> true }
                override fun body(): InputStream = ByteArrayInputStream(body.toByteArray())
                override fun sslSession(): Optional<SSLSession> = Optional.empty()
                override fun uri(): URI = r.uri()
                override fun version() = HttpClient.Version.HTTP_1_1
            }
        }
        fun query(i: Int = sent.lastIndex) = sent[i].uri().rawQuery.split('&').map { URLDecoder.decode(it, StandardCharsets.UTF_8) }
    }

    @Test fun flyrcTargetsWithQuotedNamesBlockCaCertAndNoToken() {
        assertEquals(setOf("ci-main", "private ca", "old"), rc.keys)
        val main = rc.getValue("ci-main")
        assertEquals("https://ci.example.invalid", main.api)
        assertEquals("team-a", main.team)
        assertEquals("bearer", main.tokenType)
        assertNull(main.caCert); assertFalse(main.insecure)
        val ca = rc.getValue("private ca")
        assertEquals("https://ci.internal.example:8443/", ca.api)
        assertEquals("-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----\n", ca.caCert)
        assertEquals("Bearer", ca.tokenType)
        assertTrue(rc.getValue("old").insecure)
        assertNull(rc.getValue("old").tokenType)
        assertFalse("toString never shows the token", rc.values.joinToString().contains("TOKEN"))
    }

    @Test fun getsOnlyAllowlistedPathsWithBearerAndNoRedirects() {
        val http = FakeHttp { 200 to res("build-resources.json") }
        val api = ConcourseApi(http::send)
        val r = api.buildResources(rc.getValue("ci-main"), "559573766")
        assertTrue(r is ApiResult.Ok)
        val req = http.sent.single()
        assertEquals("GET", req.method())
        assertEquals("https://ci.example.invalid/api/v1/builds/559573766/resources", req.uri().toString())
        assertEquals("Bearer TOKEN-ci-main", req.headers().firstValue("Authorization").get())
        assertThrows(IllegalArgumentException::class.java) { api.buildResources(rc.getValue("ci-main"), "1/../../teams") }

        api.resourceVersion(rc.getValue("private ca").let { FlyRcTarget(it.name, it.api, it.team, it.tokenType, it.token, false, null) },
            "team a", "payments", """{"phase":"et"}""", "app/src", mapOf("ref" to "v1.0", "commit" to "49db06a3c76d46f89a9474b92efcb30704b99360"))
        val v = http.sent.last().uri()
        assertEquals("path drops the flyrc path and encodes segments", "https://ci.internal.example:8443/api/v1/teams/team%20a/pipelines/payments/resources/app%2Fsrc/versions", v.toString().substringBefore('?'))
        assertEquals(listOf("filter=commit:49db06a3c76d46f89a9474b92efcb30704b99360", "filter=ref:v1.0", """vars={"phase":"et"}""", "limit=1"), http.query())

        val redirect = ConcourseApi(FakeHttp { 302 to "" }::send).buildResources(rc.getValue("ci-main"), "1")
        assertTrue("a redirect is reported, never followed", redirect is ApiResult.Failed && redirect.message.contains("redirect"))
        assertTrue(ConcourseApi(FakeHttp { 401 to "" }::send).buildResources(rc.getValue("ci-main"), "1") is ApiResult.Unauthorized)
        assertTrue(ConcourseApi(FakeHttp { 200 to "x".repeat(ConcourseApi.MAX_BODY + 1) }::send).buildResources(rc.getValue("ci-main"), "1") is ApiResult.Failed)
    }

    @Test fun tokenIsNotSentWithoutBearerTlsVerificationOrAPlainHttpsUrl() {
        val http = FakeHttp { 200 to "{}" }
        val api = ConcourseApi(http::send)
        assertTrue(api.buildResources(rc.getValue("old"), "1") is ApiResult.Unauthorized)
        val insecure = FlyRcTarget("x", "https://ci.example.invalid", "t", "bearer", "TOKEN", insecure = true, caCert = null)
        assertTrue(api.buildResources(insecure, "1") is ApiResult.Failed)
        val userInfo = FlyRcTarget("x", "https://user@ci.example.invalid", "t", "bearer", "TOKEN", false, null)
        assertTrue(api.buildResources(userInfo, "1") is ApiResult.Failed)
        val file = FlyRcTarget("x", "file:///etc/passwd", "t", "bearer", "TOKEN", false, null)
        assertTrue(api.buildResources(file, "1") is ApiResult.Failed)
        assertTrue("nothing was sent", http.sent.isEmpty())
        assertEquals("https://ci.example.invalid:8443", ConcourseApi.baseUrl("HTTPS://CI.example.invalid:8443/sub/path"))
    }

    @Test fun commitInputsSkipLockPoolsAndRankLinkedThenTriggeringInputs() {
        val inputs = FlyJson.buildInputs(com.google.gson.JsonParser.parseString(res("build-resources.json")))
        assertEquals(listOf("app", "app-metadata", "main-lock", "every-hour"), inputs.map { it.name })
        assertTrue(inputs[1].firstOccurrence)
        val jobInputs = listOf(JobInput("app-metadata", "app-metadata", false), JobInput("app", "payments-source", true), JobInput("main-lock", "main-lock", false))
        val types = mapOf("payments-source" to "git", "app-metadata" to "git", "main-lock" to "pool", "every-hour" to "time")
        assertEquals("trigger before job order; pool and time skipped", listOf("payments-source", "app-metadata"),
            BuildCommits.candidates(inputs, jobInputs, types, null).map { it.second })
        assertEquals("linked resource first", listOf("app-metadata", "payments-source"),
            BuildCommits.candidates(inputs, jobInputs, types, "app-metadata").map { it.second })
        assertEquals("types unknown: every SHA input", 3, BuildCommits.candidates(inputs, jobInputs, null, null).size)
        assertEquals("github-pr style types count", 1, BuildCommits.candidates(inputs.take(1), emptyList(), mapOf("app" to "github-pr"), null).size)

        val meta = FlyJson.versionMetadata(com.google.gson.JsonParser.parseString(res("versions-app.json")), inputs[0].version)!!
        val c = BuildCommits.commit(inputs[0], "payments-source", meta)
        assertEquals("49db06a3c76d46f89a9474b92efcb30704b99360", c.sha)
        assertEquals("49db06a3", c.short)
        assertEquals("payments-api-0.83.0", c.label)
        assertEquals("Jane Doe", c.author)
        assertEquals(Instant.parse("2026-10-26T16:30:06Z"), c.date)
        assertEquals("Update shared library (#996)", c.subject)
        assertTrue(c.url!!.startsWith("https://github.example/"))
        assertNull("a different version is not matched", FlyJson.versionMetadata(com.google.gson.JsonParser.parseString(res("versions-app.json")), inputs[1].version))
        assertNull("non-http urls are dropped", BuildCommits.commit(inputs[0], "r", mapOf("url" to "javascript:alert(1)")).url)
        assertEquals("PR #12", BuildCommits.label(mapOf("commit" to "49db06a3c76d46f89a9474b92efcb30704b99360", "pr" to "12")))
        assertNull("a plain SHA ref has no label", BuildCommits.label(mapOf("ref" to "e7fb5785c9a06a65b7b010a7f9a269005aa5599b")))
    }

    // Provider end to end with fake Fly and fake HTTP.
    private val now = Instant.ofEpochSecond(1765901000)
    private fun fly(name: String) = javaClass.getResource("/fly/8.3/$name")!!.readText()
    private fun ok(out: String) = CommandResult.Exited(0, out.toByteArray(), "", Duration.ZERO)

    private fun provider(http: FakeHttp, flyrc: Map<String, FlyRcTarget>): FlyCiProvider {
        val runner = FlyListingTest.Runner { args ->
            when {
                "targets" in args -> ok(fly("targets.txt"))
                "userinfo" in args -> ok(fly("userinfo.json"))
                "pipelines" in args -> ok(fly("pipelines.json"))
                "builds" in args -> ok(fly("builds.json"))
                "resources" in args -> ok("""[{"name":"source","type":"git"},{"name":"main-lock","type":"pool"}]""")
                else -> ok("[]")
            }
        }
        val fakeFly = java.nio.file.Files.createTempFile("fly", "").also { it.toFile().setExecutable(true); it.toFile().deleteOnExit() }.toString()
        val cli = FlyCli(runner) { fakeFly }
        return FlyCiProvider(cli, FlyConnection(cli) { now }, { "ci-main" }, { "" }, ConcourseApi(http::send), { flyrc }) { now }
    }

    @Test fun providerSendsTheTokenOnlyToThePipelinesOwnServer() = runBlocking {
        val http = FakeHttp { r ->
            if (r.uri().path.endsWith("/resources")) 200 to res("build-resources.json") else 200 to res("versions-app.json")
        }
        val p = provider(http, rc)
        val key = (p.pipelines() as CiResult.Success).data.first().key
        val build = BuildKey(JobKey(key, "build"), "559573766", "12")
        val r = p.buildCommits(build, listOf(JobInput("app", "source", true), JobInput("main-lock", "main-lock", false)), null)
        val commits = (r as CiResult.Success).data
        assertEquals(listOf("source"), commits.map { it.resource })
        assertEquals("Jane Doe", commits.single().author)
        assertTrue(http.sent.all { it.uri().host == "ci.example.invalid" && it.method() == "GET" })

        val elsewhere = mapOf("ci-main" to rc.getValue("ci-main").let { FlyRcTarget(it.name, "https://evil.example", it.team, it.tokenType, it.token, false, null) })
        val http2 = FakeHttp { 200 to "{}" }
        val refused = provider(http2, elsewhere).let { q -> q.pipelines(); q.buildCommits(build, emptyList(), null) }
        assertTrue(refused is CiResult.Failure)
        assertTrue("token never sent to another server", http2.sent.isEmpty())

        val expired = provider(FakeHttp { 401 to "" }, rc).let { q -> q.pipelines(); q.buildCommits(build, emptyList(), null) }
        assertEquals(FailureReason.AUTH_EXPIRED, (expired as CiResult.Failure).reason)
        assertEquals("fly -t ci-main login", expired.hint)
    }
}
