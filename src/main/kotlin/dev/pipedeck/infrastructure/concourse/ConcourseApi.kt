package dev.pipedeck.infrastructure.concourse

import com.google.gson.JsonElement
import com.google.gson.JsonParser
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.ProxySelector
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.time.Duration
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/** Outcome of one API GET; messages never contain the token or the request URL's query. */
sealed interface ApiResult<out T> {
    data class Ok<T>(val value: T) : ApiResult<T>
    data class Unauthorized(val status: Int) : ApiResult<Nothing>
    data class NotFound(val status: Int) : ApiResult<Nothing>
    data class Failed(val message: String, val timeout: Boolean = false, val offline: Boolean = false) : ApiResult<Nothing>
}

/**
 * Read-only Concourse API access with a `fly login` bearer token (decision 86). Only GET, only the allowlisted
 * paths below, no redirects (the Authorization header must never follow one), bounded time and body size.
 */
class ConcourseApi(private val send: (HttpRequest, SSLContext?) -> HttpResponse<InputStream> = ::defaultSend) {

    /** `GET /api/v1/builds/{id}/resources`: the build's inputs (name, version, first_occurrence). */
    fun buildResources(t: FlyRcTarget, buildId: String): ApiResult<JsonElement> {
        require(BUILD_ID.matches(buildId)) { "build id" }
        return get(t, "/api/v1/builds/$buildId/resources", emptyList())
    }

    /** `GET .../resources/{r}/versions?filter=k:v…&vars=…&limit=1`: the version with exactly these fields, with metadata. */
    fun resourceVersion(t: FlyRcTarget, team: String, pipeline: String, instanceVarsJson: String?, resource: String,
                        version: Map<String, String>): ApiResult<JsonElement> {
        val query = version.toSortedMap().map { (k, v) -> "filter" to "$k:$v" } +
            listOfNotNull(instanceVarsJson?.let { "vars" to it }) + ("limit" to "1")
        return get(t, "/api/v1/teams/${seg(team)}/pipelines/${seg(pipeline)}/resources/${seg(resource)}/versions", query)
    }

    private fun get(t: FlyRcTarget, path: String, query: List<Pair<String, String>>): ApiResult<JsonElement> {
        check(ALLOWED.any { it.matches(path) }) { "path not allowlisted" }
        val token = t.token
        if (t.tokenType?.lowercase() != "bearer" || token.isNullOrBlank()) return ApiResult.Unauthorized(0)
        if (t.insecure) return ApiResult.Failed("The target skips TLS verification (insecure: true); PipeDeck does not send the token without it.")
        val base = baseUrl(t.api) ?: return ApiResult.Failed("The target's API URL is not an http(s) URL.")
        if (query.any { (k, v) -> k.any(Char::isISOControl) || v.any(Char::isISOControl) }) return ApiResult.Failed("Unexpected characters in the request.")
        val qs = if (query.isEmpty()) "" else "?" + query.joinToString("&") { (k, v) -> enc(k) + "=" + enc(v) }
        val request = HttpRequest.newBuilder(URI.create(base + path + qs))
            .GET().timeout(TIMEOUT)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
            .build()
        val ssl = try { t.caCert?.let(::sslWithExtraCa) } catch (_: Exception) {
            return ApiResult.Failed("The target's ca_cert could not be read.")
        }
        val response = try {
            send(request, ssl)
        } catch (e: java.net.http.HttpTimeoutException) {
            return ApiResult.Failed("The Concourse API did not answer in time.", timeout = true)
        } catch (e: java.net.ConnectException) {
            return ApiResult.Failed("The Concourse API could not be reached.", offline = true)
        } catch (e: java.io.IOException) {
            return ApiResult.Failed("The Concourse API request failed (${e.javaClass.simpleName}).", offline = true)
        }
        response.body().use { body ->
            return when (val s = response.statusCode()) {
                200 -> {
                    val bytes = body.readNBytes(MAX_BODY + 1)
                    if (bytes.size > MAX_BODY) ApiResult.Failed("The Concourse API response was too large.")
                    else try { ApiResult.Ok(JsonParser.parseString(String(bytes, StandardCharsets.UTF_8))) }
                    catch (_: Exception) { ApiResult.Failed("The Concourse API returned something other than JSON.") }
                }
                401 -> ApiResult.Unauthorized(s)
                403 -> ApiResult.Unauthorized(s)
                404 -> ApiResult.NotFound(s)
                in 300..399 -> ApiResult.Failed("The Concourse API redirected (HTTP $s); redirects are not followed.")
                else -> ApiResult.Failed("The Concourse API answered HTTP $s.")
            }
        }
    }

    companion object {
        val TIMEOUT: Duration = Duration.ofSeconds(10)
        const val MAX_BODY = 2 * 1024 * 1024
        private val BUILD_ID = Regex("[0-9]{1,19}")
        private val SEG = "[^/?#]+"
        private val ALLOWED = listOf(
            Regex("/api/v1/builds/[0-9]{1,19}/resources"),
            Regex("/api/v1/teams/$SEG/pipelines/$SEG/resources/$SEG/versions"),
        )

        /** Scheme, host and port of [api] (any path dropped), or null if it is not http(s). */
        fun baseUrl(api: String): String? {
            val u = try { URI(api.trim()) } catch (_: Exception) { return null }
            val scheme = u.scheme?.lowercase()
            if ((scheme != "https" && scheme != "http") || u.host.isNullOrBlank() || u.rawUserInfo != null) return null
            return "$scheme://${u.host.lowercase()}${if (u.port != -1) ":${u.port}" else ""}"
        }

        private fun enc(s: String) = URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20")
        private fun seg(s: String): String {
            require(s.isNotEmpty() && s.none(Char::isISOControl)) { "segment" }
            return enc(s)
        }

        private fun defaultSend(request: HttpRequest, ssl: SSLContext?): HttpResponse<InputStream> {
            val builder = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(TIMEOUT)
                .proxy(ProxySelector.getDefault() ?: HttpClient.Builder.NO_PROXY)
            if (ssl != null) builder.sslContext(ssl)
            return builder.build().send(request, HttpResponse.BodyHandlers.ofInputStream())
        }

        /** The JVM's default trust plus the target's `ca_cert` (as Fly adds it to the system pool). */
        fun sslWithExtraCa(pem: String): SSLContext {
            val certs = CertificateFactory.getInstance("X.509").generateCertificates(ByteArrayInputStream(pem.toByteArray())).filterIsInstance<X509Certificate>()
            require(certs.isNotEmpty())
            val extra = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null, null)
                certs.forEachIndexed { i, c -> setCertificateEntry("flyrc-ca-$i", c) }
            }
            val default = trustManager(null)
            val custom = trustManager(extra)
            val both = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = default.checkClientTrusted(chain, authType)
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                    try { default.checkServerTrusted(chain, authType) } catch (e: java.security.cert.CertificateException) { custom.checkServerTrusted(chain, authType) }
                }
                override fun getAcceptedIssuers(): Array<X509Certificate> = default.acceptedIssuers + custom.acceptedIssuers
            }
            return SSLContext.getInstance("TLS").apply { init(null, arrayOf(both), null) }
        }

        private fun trustManager(ks: KeyStore?): X509TrustManager =
            TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(ks) }
                .trustManagers.filterIsInstance<X509TrustManager>().first()
    }
}
