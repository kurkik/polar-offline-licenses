package io.github.kurkik.offlinelicenses.kotlin

import io.github.kurkik.offlinelicenses.Deployment
import io.github.kurkik.offlinelicenses.Deployments
import io.github.kurkik.offlinelicenses.FileKeyStore
import io.github.kurkik.offlinelicenses.InMemoryKeyStore
import io.github.kurkik.offlinelicenses.LastSeen
import io.github.kurkik.offlinelicenses.LeaseClient
import io.github.kurkik.offlinelicenses.LicensingConfig
import io.github.kurkik.offlinelicenses.VerifierConfig
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Path
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.toJavaDuration

/** The builders give exactly what the Java builders give. */
class DslTest {
    @TempDir
    lateinit var dir: Path

    private val key1 = Vectors.root["public_keys"].let { @Suppress("UNCHECKED_CAST") (it as Map<String, String>) }

    @Test
    fun verifierConfigMatchesJavaBuilder() {
        val kotlin = verifierConfig {
            publicKey("test-1", key1.getValue("test-1"))
            publicKeys("test-2:${key1.getValue("test-2")}")
            environment = "test"
            acceptedProducts("all")
            acceptedProducts(listOf("review", "all"))
            clockSkew = 90.seconds
        }
        val java = VerifierConfig.builder()
            .publicKey("test-1", key1.getValue("test-1"))
            .publicKey("test-2", key1.getValue("test-2"))
            .environment("test")
            .acceptedProducts("all", "review")
            .clockSkew(java.time.Duration.ofSeconds(90))
            .build()
        assertEquals(java, kotlin)
        assertEquals(listOf("test-1", "test-2"), kotlin.publicKeys().keys.toList(), "order is kept")
        assertEquals(VerifierConfig.DEFAULT_CLOCK_SKEW, verifierConfig { environment = "x"; acceptedProducts("a") }.clockSkew())
    }

    @Test
    fun verifierConfigErrors() {
        val noEnv = assertFailsWith<IllegalArgumentException> { verifierConfig { acceptedProducts("all") } }
        assertTrue(noEnv.message!!.startsWith("environment is required"), noEnv.message)
        assertFailsWith<IllegalArgumentException> { verifierConfig { environment = "test" } }
        assertFailsWith<IllegalArgumentException> {
            verifierConfig { environment = "test"; acceptedProducts("all"); publicKey("k", "not-a-key") }
        }
        assertFailsWith<IllegalArgumentException> {
            verifierConfig { environment = "test"; acceptedProducts("all"); clockSkew = (-1).seconds }
        }
    }

    @Test
    fun verifierConfigCopy() {
        val base = verifierConfig { publicKeys(key1); environment = "test"; acceptedProducts("all"); clockSkew = 1.minutes }
        assertEquals(base, base.copy { })
        val more = base.copy { acceptedProducts("review"); environment = "sandbox" }
        assertEquals(setOf("all", "review"), more.acceptedProducts())
        assertEquals("sandbox", more.environment())
        assertEquals(base.publicKeys(), more.publicKeys())
        assertEquals(1.minutes.toJavaDuration(), more.clockSkew())
        val fewer = base.copy { publicKeys.remove("test-2") }
        assertEquals(setOf("test-1"), fewer.publicKeys().keys)
    }

    @Test
    fun deploymentInVerifierConfig() {
        val sandbox = Deployments.get("sandbox")
        assertEquals(sandbox.verifierConfig("all", "review"), verifierConfig { deployment(sandbox); acceptedProducts("all", "review") })
        assertEquals(sandbox.verifierConfig("all"), sandbox.verifier("all").config())
    }

    private fun javaConfig(): LicensingConfig = LicensingConfig.builder()
        .deployment(Deployments.get("sandbox"), "all", "review")
        .namespace("review")
        .cacheDirectory(dir)
        .environmentPrefixes("ACME_REVIEW", "ACME")
        .leaseVariables("EXTRA_LEASE")
        .leaseFileVariables("EXTRA_LEASE_FILE")
        .keyVariables("EXTRA_KEY")
        .keyPrefixes("ACME-ALL-", "ACME-REVIEW-")
        .renewInterval(java.time.Duration.ofHours(12))
        .firstFetchTimeout(java.time.Duration.ofSeconds(5))
        .endingSoon(java.time.Duration.ofDays(7))
        .requestTimeout(java.time.Duration.ofSeconds(20))
        .build()

    @Test
    fun licensingConfigMatchesJavaBuilder() {
        val kotlin = licensingConfig {
            deployment(Deployments.get("sandbox"), "all", "review")
            namespace = "review"
            cacheDirectory = dir
            environmentPrefixes("ACME_REVIEW", "ACME")
            leaseVariables("EXTRA_LEASE")
            leaseFileVariables("EXTRA_LEASE_FILE")
            keyVariables += "EXTRA_KEY"
            keyPrefixes("ACME-ALL-", "ACME-REVIEW-")
            renewInterval = 12.hours
            firstFetchTimeout = 5.seconds
            endingSoon = 7.days
            requestTimeout = 20.seconds
        }
        assertEquals(javaConfig(), kotlin)
        assertEquals(
            listOf("ACME_REVIEW_LICENSE_LEASE", "ACME_LICENSE_LEASE", "EXTRA_LEASE"),
            kotlin.leaseVariables(),
        )
    }

    @Test
    fun licensingConfigDefaultsAndExplicitServer() {
        val config = licensingConfig {
            verifier { publicKeys(key1); environment = "test"; acceptedProducts("all") }
            serverUrl("https://licensing.example.com")
            namespace = "cli"
            cacheDirectory = dir
        }
        assertEquals(URI.create("https://licensing.example.com"), config.serverUrl())
        assertEquals(LicensingConfig.DEFAULT_RENEW_INTERVAL, config.renewInterval())
        assertEquals(LicensingConfig.DEFAULT_FIRST_FETCH_TIMEOUT, config.firstFetchTimeout())
        assertEquals(LicensingConfig.DEFAULT_ENDING_SOON, config.endingSoon())
        assertEquals(LicensingConfig.DEFAULT_REQUEST_TIMEOUT, config.requestTimeout())
        assertEquals(emptyList(), config.keyVariables())
    }

    @Test
    fun licensingConfigErrors() {
        val sandbox = Deployments.get("sandbox")
        fun message(block: LicensingConfigBuilder.() -> Unit) =
            assertFailsWith<IllegalArgumentException> { licensingConfig(block) }.message!!
        assertTrue(message { serverUrl("http://x"); namespace = "n"; cacheDirectory = dir }.startsWith("verifier is required"))
        assertTrue(message { verifier = sandbox.verifierConfig("all"); namespace = "n"; cacheDirectory = dir }.startsWith("serverUrl is required"))
        assertTrue(message { deployment(sandbox, "all"); cacheDirectory = dir }.startsWith("namespace is required"))
        assertTrue(message { deployment(sandbox, "all"); namespace = "n" }.startsWith("cacheDirectory is required"))
        assertEquals("the deployment has no server URL", message {
            deployment(Deployment(null, "own", "k", emptyMap()), "all")
        })
        message { deployment(sandbox, "all"); namespace = "n"; cacheDirectory = dir; renewInterval = 0.seconds }
        message { deployment(sandbox, "all"); namespace = "bad/namespace"; cacheDirectory = dir }
    }

    @Test
    fun licensingConfigCopyAndVerifierBlock() {
        val base = javaConfig()
        assertEquals(base, base.copy { })
        val changed = base.copy {
            namespace = "cli"
            keyPrefixes("ACME-CLI-")
            verifier { acceptedProducts("cli") }
        }
        assertEquals("cli", changed.namespace())
        assertEquals(listOf("ACME-ALL-", "ACME-REVIEW-", "ACME-CLI-"), changed.keyPrefixes())
        assertEquals(setOf("all", "review", "cli"), changed.verifier().acceptedProducts())
        assertEquals(base.verifier().publicKeys(), changed.verifier().publicKeys())
        assertEquals(base.serverUrl(), changed.serverUrl())
    }

    @Test
    fun defaultCacheDirectory() {
        val config = licensingConfig {
            deployment(Deployments.get("sandbox"), "all")
            namespace = "n"
            defaultCacheDirectory("acme-kotlin-test", "ACME_KOTLIN_TEST_CACHE_UNSET")
        }
        assertEquals(LeaseCacheDefault.of("acme-kotlin-test", "ACME_KOTLIN_TEST_CACHE_UNSET"), config.cacheDirectory())
    }

    @OptIn(ExperimentalTime::class)
    @Test
    fun licensingRuntimeOptions() {
        val store = InMemoryKeyStore("ACME-ALL-1")
        val client = LeaseClient("http://127.0.0.1:9", timeout = 3.seconds)
        val lastSeen = LastSeen(dir.resolve("seen"))
        val l = licensing(javaConfig()) {
            keyStore = store
            this.client = client
            this.lastSeen = lastSeen
            environment(mapOf("ACME_LICENSE_KEY" to "ACME-ALL-2"))
            clock(FixedKotlinClock(Instant.ofEpochSecond(1_798_761_600)))
        }
        l.use {
            assertEquals(javaConfig(), it.config())
            assertSame(store, it.keyStore())
            assertSame(client, it.client())
            assertSame(lastSeen, it.lastSeen())
            assertEquals(Instant.ofEpochSecond(1_798_761_600), it.status().checkedAt())
            assertEquals("ACME_LICENSE_KEY", it.status().skipped().first().source().name())
        }
        val fromFile = licensing {
            deployment(Deployments.get("sandbox"), "all")
            namespace = "n"
            cacheDirectory = dir
            keyStore = FileKeyStore.single(dir.resolve("key"))
            environment = { null }
        }
        fromFile.use { assertTrue(it.status().skipped().isEmpty()) }
    }
}

/** `LeaseCache.defaultDirectory`, for comparing. */
private object LeaseCacheDefault {
    fun of(app: String, variable: String): Path = io.github.kurkik.offlinelicenses.LeaseCache.defaultDirectory(app, variable)
}

@OptIn(ExperimentalTime::class)
private class FixedKotlinClock(private val at: Instant) : kotlin.time.Clock {
    override fun now(): kotlin.time.Instant = kotlin.time.Instant.fromEpochSeconds(at.epochSecond)
}
