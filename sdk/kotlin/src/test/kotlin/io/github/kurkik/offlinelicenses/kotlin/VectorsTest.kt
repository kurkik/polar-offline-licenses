package io.github.kurkik.offlinelicenses.kotlin

import io.github.kurkik.offlinelicenses.CacheEntry
import io.github.kurkik.offlinelicenses.Holder
import io.github.kurkik.offlinelicenses.HolderLine
import io.github.kurkik.offlinelicenses.LastSeen
import io.github.kurkik.offlinelicenses.LeaseCache
import io.github.kurkik.offlinelicenses.Reason
import io.github.kurkik.offlinelicenses.VerificationResult
import io.github.kurkik.offlinelicenses.VerifierConfig
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Instant
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration
import kotlin.time.toKotlinDuration

/** Every case of `sdk/testdata/vectors.json`, through the Kotlin API. */
@Suppress("UNCHECKED_CAST")
class VectorsTest {
    private val v = Vectors.root
    private val vectorKeys = v["public_keys"] as Map<String, String>
    private val skew = (v["clock_skew_seconds"] as Long).seconds

    @Test
    fun formatAndReasonOrder() {
        assertEquals(1L, v["format"])
        assertEquals(v["reasons"], Reason.entries.map { it.code() }, "Reason constants are in the documented order")
        assertEquals(VerifierConfig.DEFAULT_CLOCK_SKEW, skew.toJavaDuration())
        assertEquals(skew, verifierConfig { environment = "test"; acceptedProducts("all") }.clockSkew().toKotlinDuration())
    }

    @TestFactory
    fun verify(): List<DynamicTest> {
        val cases = v["verify"] as List<Map<String, Any?>>
        assertTrue(cases.size >= 49)
        return cases.map { c ->
            dynamicTest(c["name"] as String) {
                val verifier = verifier {
                    publicKeys(vectorKeys)
                    environment = c["env"] as String
                    acceptedProducts(c["accepted_products"] as List<String>)
                    clockSkew = skew
                }
                val now = Instant.ofEpochSecond(c["now"] as Long)
                val lastSeen = (c["last_seen"] as Long?)?.let(Instant::ofEpochSecond)
                val token = c["token"] as String
                val result = verifier.verify(token, now, lastSeen)
                val expected = c["expected"] as Map<String, Any?>
                if (expected["valid"] == true) {
                    val lease = assertNotNull(result.leaseOrNull(), "${c["name"]}: $result")
                    assertIs<VerificationResult.Valid>(result)
                    assertNull(result.reasonOrNull())
                    assertEquals(lease, result.signedLeaseOrNull())
                    val claims = expected["lease"] as Map<String, Any?>
                    assertEquals(claims, lease.claims())
                    assertEquals(1, lease.version())
                    assertEquals(claims["env"], lease.env())
                    assertEquals(claims["lic"], lease.lic())
                    assertEquals(claims["products"], lease.products())
                    assertEquals(claims["basis"], lease.basis())
                    assertEquals(claims["iat"], lease.iat())
                    assertEquals(claims["exp"], lease.exp())
                    val holder = claims["holder"] as Map<String, Any?>
                    assertEquals(holder["name"], lease.holder().name())
                    assertEquals(holder["email_masked"], lease.holder().emailMasked())
                    assertEquals(expected["holder_text"], lease.holderText())
                    assertEquals(token.trim(), lease.token())
                    assertEquals((lease.exp() - now.epochSecond).seconds, lease.timeLeft(now))
                } else {
                    assertIs<VerificationResult.Invalid>(result, "${c["name"]}: $result")
                    assertNull(result.leaseOrNull())
                    assertEquals(expected["reason"], result.reasonOrNull()?.code(), c["name"] as String)
                    var seen: Reason? = null
                    result.onValid { error("not valid") }.onInvalid { reason, _ -> seen = reason }
                    assertEquals(result.reason(), seen)
                }
            }
        }
    }

    @TestFactory
    fun holderLine(): List<DynamicTest> {
        val section = v["holder_line"] as Map<String, Any?>
        return (section["cases"] as List<Map<String, Any?>>).map { c ->
            dynamicTest("holder ${c["holder"]} -> \"${c["text"]}\"") {
                val h = c["holder"] as Map<String, Any?>
                val holder = Holder(h["name"] as String?, h["email_masked"] as String?)
                assertEquals(c["text"], HolderLine.holderText(holder))
                assertEquals(c["text"], holder.text())
            }
        }
    }

    @Test
    fun cacheFiles(@TempDir dir: Path) {
        val cache = v["cache"] as Map<String, Any?>
        val namespace = cache["namespace"] as String
        val key = cache["key"] as String
        assertEquals(cache["sha256_hex"], LeaseCache.keyHash(key))
        assertEquals(cache["file_name"], LeaseCache.fileName(namespace, key))
        val leaseCache = LeaseCache(dir, namespace)
        assertNull(leaseCache.readOrNull(key))

        // Another SDK's file is read the same way.
        val content = cache["file_content"] as Map<String, Any?>
        leaseCache.file(key).writeText(Vectors.toJson(content).toString())
        val entry: CacheEntry = assertNotNull(leaseCache.readOrNull(key))
        assertEquals(content["lease"], entry.lease())
        assertEquals(content["renewal_attempted_at"], entry.renewalAttemptedAt())
        assertEquals(content["last_result"], entry.lastResult().code())

        // And this SDK writes the same content.
        leaseCache.write(key, entry)
        assertEquals(content, Vectors.plain(kotlinx.serialization.json.Json.parseToJsonElement(leaseCache.file(key).readText())))

        // The cached lease passes with the vectors' keys.
        val verifier = verifier { publicKeys(vectorKeys); environment = "test"; acceptedProducts("all") }
        assertNotNull(verifier.verify(entry.lease(), Instant.ofEpochSecond(1798761600L)).leaseOrNull())

        // The last-seen file.
        assertEquals(cache["last_seen_file_name"], LastSeen.fileName(namespace))
        val lastSeen = LastSeen(dir, namespace)
        assertNull(lastSeen.readOrNull())
        val lastSeenContent = cache["last_seen_file_content"] as String
        val at = Instant.ofEpochSecond(lastSeenContent.trim().toLong())
        assertTrue(lastSeen.record(at))
        assertEquals(lastSeenContent, dir.resolve(cache["last_seen_file_name"] as String).readText())
        assertEquals(at, lastSeen.readOrNull())
    }
}
