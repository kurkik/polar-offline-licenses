package io.github.kurkik.offlinelicenses.kotlin

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.github.kurkik.offlinelicenses.VerifierConfig
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Path
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.readText

/** `sdk/testdata/vectors.json`, read at test time (never copied), as plain Kotlin values (numbers are `Long`). */
@Suppress("UNCHECKED_CAST")
object Vectors {
    val file: Path = Path.of("..", "testdata", "vectors.json")
    val root: Map<String, Any?> = plain(Json.parseToJsonElement(file.readText())) as Map<String, Any?>

    fun plain(e: JsonElement): Any? = when (e) {
        JsonNull -> null
        is JsonObject -> e.mapValues { plain(it.value) }
        is JsonArray -> e.map { plain(it) }
        is JsonPrimitive -> when {
            e.isString -> e.content
            e.booleanOrNull != null -> e.booleanOrNull
            e.longOrNull != null -> e.longOrNull
            else -> e.content.toDouble()
        }
    }

    fun toJson(value: Any?): JsonElement = when (value) {
        null -> JsonNull
        is String -> JsonPrimitive(value)
        is Number -> JsonPrimitive(value)
        is Boolean -> JsonPrimitive(value)
        is Map<*, *> -> JsonObject(value.entries.associate { (k, v) -> k as String to toJson(v) })
        is Iterable<*> -> JsonArray(value.map { toJson(it) })
        else -> error("not JSON: $value")
    }
}

/** Signs test leases with a key generated for the test run. */
class TestSigner(val kid: String = "unit-1") {
    private val keys: KeyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()

    /** The raw 32-byte public key, base64url: the last 32 bytes of the X.509 encoding. */
    val publicKey: String = keys.public.encoded.let { b64(it.copyOfRange(it.size - 32, it.size)) }

    fun config(vararg accepted: String = arrayOf("all", "review")): VerifierConfig = verifierConfig {
        publicKey(kid, publicKey)
        environment = ENV
        acceptedProducts(*accepted)
    }

    fun sign(claims: Map<String, Any?>, header: Map<String, Any?> = header(kid)): String {
        val signed = b64(Vectors.toJson(header).toString().toByteArray()) + "." +
            b64(Vectors.toJson(claims).toString().toByteArray())
        val s = Signature.getInstance("Ed25519")
        s.initSign(keys.private)
        s.update(signed.toByteArray(Charsets.US_ASCII))
        return signed + "." + b64(s.sign())
    }

    /** A lease for product `all`, issued at [iat], valid for [ttl] seconds. */
    fun lease(iat: Long, ttl: Long, lic: String = "00000000-0000-4000-8000-000000000001"): String =
        sign(claims(iat, ttl) + ("lic" to lic))

    companion object {
        const val ENV = "test"

        fun b64(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

        fun header(kid: String): Map<String, Any?> = mapOf("alg" to "EdDSA", "typ" to "offline-lease+jwt", "kid" to kid)

        fun claims(iat: Long, ttl: Long): Map<String, Any?> = mapOf(
            "v" to 1L,
            "env" to ENV,
            "lic" to "00000000-0000-4000-8000-000000000001",
            "products" to listOf("all"),
            "holder" to mapOf("name" to "Jane D.", "email_masked" to "j•••@example.com"),
            "basis" to "renewing",
            "iat" to iat,
            "exp" to iat + ttl,
        )
    }
}

/** A lease server on the JDK's `HttpServer`: each request gets [handler]'s answer. */
class FakeServer : AutoCloseable {
    data class Seen(val method: String, val path: String, val body: String)

    data class Answer(val status: Int, val body: String) {
        companion object {
            fun lease(token: String) = Answer(200, """{"lease":"$token","expires_at":"2027-01-01T00:00:00Z"}""")
        }
    }

    val requests: MutableList<Seen> = CopyOnWriteArrayList()
    val count = AtomicInteger()

    @Volatile
    var handler: (Seen) -> Answer = { Answer(500, """{"error":"internal"}""") }

    private val server: HttpServer =
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            executor = Executors.newCachedThreadPool { r -> Thread(r, "fake-server").apply { isDaemon = true } }
            createContext("/") { handle(it) }
            start()
        }

    val url: URI get() = URI.create("http://${server.address.hostString}:${server.address.port}")

    private fun handle(ex: HttpExchange) {
        try {
            val seen = Seen(ex.requestMethod, ex.requestURI.path, ex.requestBody.readBytes().decodeToString())
            requests += seen
            count.incrementAndGet()
            val a = runCatching { handler(seen) }.getOrElse { Answer(500, """{"error":"${it.javaClass.simpleName}"}""") }
            val bytes = a.body.toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(a.status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
            if (bytes.isNotEmpty()) ex.responseBody.use { it.write(bytes) }
        } catch (_: IOException) {
            // The client went away.
        } finally {
            ex.close()
        }
    }

    override fun close() = server.stop(0)
}

/** A clock the test moves by hand. */
class MutableClock(@Volatile var now: Instant) : java.time.Clock() {
    override fun getZone(): ZoneId = ZoneOffset.UTC
    override fun withZone(zone: ZoneId): java.time.Clock = this
    override fun instant(): Instant = now
}
