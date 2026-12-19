package dev.pipedeck

import dev.pipedeck.infrastructure.cli.ProcessCommandRunner
import dev.pipedeck.infrastructure.fly.FlyExecutable
import dev.pipedeck.infrastructure.fly.FlyLogin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeFalse
import org.junit.Before
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

/** The user-started `fly login -b` (decision 58), through a real process with a fake `fly` script. */
class FlyLoginTest {
    private lateinit var dir: Path
    private lateinit var fly: Path

    @Before fun setUp() {
        assumeFalse("fake fly is a shell script", System.getProperty("os.name").startsWith("Windows"))
        dir = Files.createTempDirectory("pipedeck-flylogin")
        fly = dir.resolve("fly")
        Files.writeString(fly, """
            |#!/bin/sh
            |echo "$*" > '$dir/argv'
            |MODE=$(cat '$dir/mode')
            |echo "logging in to team 'main'"
            |echo
            |echo "navigate to the following URL in your browser:"
            |echo
            |echo "  https://ci.example.test/login?fly_port=51234"
            |echo
            |printf "or enter token manually (input hidden): "
            |# stdin is /dev/null: a token prompt must not block.
            |read -r TOKEN
            |case "${'$'}MODE" in
            |  ok) echo; echo "target saved"; exit 0 ;;
            |  fail) echo "error: x509: certificate signed by unknown authority SECRET-DETAIL" >&2; exit 1 ;;
            |  hang) sleep 30 ;;
            |esac
            |""".trimMargin())
        fly.toFile().setExecutable(true)
    }

    private fun login(mode: String, timeout: Duration = Duration.ofSeconds(10)): Pair<FlyLogin.Outcome, String?> = runBlocking {
        Files.writeString(dir.resolve("mode"), mode)
        var url: String? = null
        val outcome = FlyLogin(ProcessCommandRunner(), { FlyExecutable.Resolution.Found(fly, true) }, timeout).login("ci-main") { url = it }
        outcome to url
    }

    @Test fun successRunsExactlyLoginWithBrowserAndReportsTheSignInUrl() {
        val (outcome, url) = login("ok")
        assertEquals(FlyLogin.Outcome.Success, outcome)
        assertEquals("https://ci.example.test/login?fly_port=51234", url)
        assertEquals("-t ci-main login -b", Files.readString(dir.resolve("argv")).trim())
    }

    @Test fun failureIsClassifiedWithoutEchoingStderr() {
        val (outcome, _) = login("fail")
        outcome as FlyLogin.Outcome.Failed
        assertFalse("SECRET-DETAIL" in outcome.message)
        assertTrue("certificate" in outcome.message)
    }

    @Test fun abandonedLoginTimesOutAndStopsTheProcess() {
        val started = System.nanoTime()
        val (outcome, url) = login("hang", Duration.ofMillis(1500))
        assertEquals(FlyLogin.Outcome.TimedOut, outcome)
        // The fake waits 30s: returning promptly proves the process was killed, not waited for.
        assertTrue(Duration.ofNanos(System.nanoTime() - started) < Duration.ofSeconds(10))
        assertNotNull(url)
    }

    @Test fun refusesFlagLikeOrBlankTargets() = runBlocking {
        val l = FlyLogin(ProcessCommandRunner(), { FlyExecutable.Resolution.Found(fly, true) })
        listOf("", "-c", "a b").forEach { assertTrue(l.login(it) {} is FlyLogin.Outcome.Failed) }
        assertFalse(Files.exists(dir.resolve("argv")))
    }

    @Test fun signInUrlNeedsFlysCallbackPort() {
        assertNull(FlyLogin.signInUrl("see https://concourse-ci.org/docs for help"))
        assertEquals("http://localhost:8080/login?fly_port=1", FlyLogin.signInUrl("open http://localhost:8080/login?fly_port=1."))
    }

    @Test fun pastedTokensAreNormalizedOrRefused() {
        fun n(s: String) = FlyLogin.normalizeToken(s.toCharArray())
        assertEquals("Bearer abc.def", n("  abc.def\n"))
        assertEquals("Bearer abc.def", n("bearer abc.def"))
        assertEquals("Bearer abc.def", n("\"Bearer abc.def\""))
        assertNull(n(""))
        assertEquals("Bearer abc.def", n("Bearer Bearer abc.def"))
        assertEquals("Bearer + 7 characters", FlyLogin.shape("Bearer abc.def"))
        assertNull(n("Bearer abc def"))
        assertNull(n("--flag abc"))
        assertNull(n("abc\u0007"))
    }

    @Test fun callbackPortIsOnlyAPlainNumber() {
        assertEquals(51234, FlyLogin.callbackPort("https://ci.example/login?fly_port=51234"))
        assertEquals(51234, FlyLogin.callbackPort("https://ci.example/login?a=1&fly_port=51234&b=2"))
        assertNull(FlyLogin.callbackPort("https://ci.example/login?fly_port=51234@evil.example"))
        assertNull(FlyLogin.callbackPort("https://ci.example/login?fly_port=99999"))
        assertNull(FlyLogin.callbackPort("https://ci.example/login"))
    }

    @Test fun tokenIsPostedToFlysLoopbackCallbackOnly() {
        val received = java.util.concurrent.atomic.AtomicReference<String>()
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/") { ex ->
            received.set(ex.requestMethod + " " + String(ex.requestBody.readAllBytes()))
            ex.sendResponseHeaders(200, -1); ex.close()
        }
        server.start()
        try {
            val login = FlyLogin(ProcessCommandRunner(), { FlyExecutable.Resolution.NotFound("unused") })
            val token = "abc.def".toCharArray()
            // The page host is ignored: the token only ever goes to 127.0.0.1.
            val result = login.deliverToken("https://ci.example/login?fly_port=${server.address.port}", token)
            assertEquals(FlyLogin.Delivery.Sent("Bearer + 7 characters"), result)
            assertEquals("POST token=Bearer+abc.def", received.get())
        } finally {
            server.stop(0)
        }
        val gone = FlyLogin(ProcessCommandRunner(), { FlyExecutable.Resolution.NotFound("unused") })
            .deliverToken("https://ci.example/login?fly_port=${server.address.port}", "abc".toCharArray())
        assertTrue(gone is FlyLogin.Delivery.Rejected)
    }
}
