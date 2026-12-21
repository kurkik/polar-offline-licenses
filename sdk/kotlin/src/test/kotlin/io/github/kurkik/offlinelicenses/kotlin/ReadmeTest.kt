package io.github.kurkik.offlinelicenses.kotlin

import io.github.kurkik.offlinelicenses.Deployments
import io.github.kurkik.offlinelicenses.HttpTransport
import io.github.kurkik.offlinelicenses.InMemoryKeyStore
import io.github.kurkik.offlinelicenses.Reason
import io.github.kurkik.offlinelicenses.VerificationResult
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** The README's quick starts, as written there (without the network and without exiting). */
class ReadmeTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun offlineKeysOnly() {
        val verifier = Deployments.get("sandbox").verifier("all", "review")
        val lines = ArrayList<String>()
        when (val result = verifier.verify(System.getenv("ACME_KOTLIN_README_UNSET").orEmpty())) {
            is VerificationResult.Valid -> lines += "Licensed to ${result.lease().holderText()}"
            is VerificationResult.Invalid -> lines += "Offline key refused: ${result.reason()}"
        }
        assertEquals(listOf("Offline key refused: ${Reason.MALFORMED}"), lines)
    }

    @Test
    fun licenseKeysWithLicensing() {
        val myKeychainStore = InMemoryKeyStore()
        val refused = licensing {
            deployment(Deployments.get("sandbox"), "all", "review")
            namespace = "review"
            cacheDirectory = dir
            environmentPrefixes("ACME_REVIEW", "ACME")
            keyPrefixes("ACME-ALL-", "ACME-REVIEW-")
            keyStore = myKeychainStore
            environment = { null }
            transport = HttpTransport { error("no network in this test") }
        }.use { licensing ->
            val status = licensing.check()
            val refused = "all" !in status && "review" !in status
            if (!refused) println(status.leaseOrNull()!!.holderLine("Acme Review"))
            licensing.awaitIdle(2.seconds)
            refused
        }
        assertTrue(refused, "no key anywhere: refused")
    }
}
