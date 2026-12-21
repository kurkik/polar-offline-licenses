package io.github.kurkik.offlinelicenses.kotlin

import io.github.kurkik.offlinelicenses.CacheEntry
import io.github.kurkik.offlinelicenses.Deployment
import io.github.kurkik.offlinelicenses.HttpTransport
import io.github.kurkik.offlinelicenses.KeyStore
import io.github.kurkik.offlinelicenses.LastSeen
import io.github.kurkik.offlinelicenses.Lease
import io.github.kurkik.offlinelicenses.LeaseCache
import io.github.kurkik.offlinelicenses.LeaseClient
import io.github.kurkik.offlinelicenses.LicenseStatus
import io.github.kurkik.offlinelicenses.Licensing
import io.github.kurkik.offlinelicenses.LicensingConfig
import io.github.kurkik.offlinelicenses.RenewalResult
import io.github.kurkik.offlinelicenses.VerifierConfig
import java.net.URI
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.Executor
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.ExperimentalTime
import kotlin.time.toJavaDuration
import kotlin.time.toKotlinDuration

/**
 * Builds a [LicensingConfig]: where keys come from, the server, the cache and the durations of docs/validating.md.
 *
 * Get one from [licensingConfig], [licensing] or [LicensingConfig.copy]. The variable and prefix lists only grow:
 * each call adds to them.
 */
@OfflineLicensesDsl
public open class LicensingConfigBuilder internal constructor() {
    /** The check's settings. Required: set it, call [verifier] or [deployment]. */
    public var verifier: VerifierConfig? = null

    /** The lease server (`SERVER_URL`). Required: set it, or call [deployment]. */
    public var serverUrl: URI? = null

    /** The product's namespace in cache file names, `lease-<namespace>-<sha256>.json`. Required. */
    public var namespace: String? = null

    /** Where lease files and the last-seen file are kept. Required; see [defaultCacheDirectory]. */
    public var cacheDirectory: Path? = null

    /** Variables holding an offline key (source 1), in order. */
    public val leaseVariables: MutableList<String> = ArrayList()

    /** Variables naming a file that holds an offline key (source 2), in order. */
    public val leaseFileVariables: MutableList<String> = ArrayList()

    /** Variables holding a license key (source 3), in order. */
    public val keyVariables: MutableList<String> = ArrayList()

    /** Accepted license key prefixes, such as `ACME-REVIEW-`. Empty: every key goes to the server. */
    public val keyPrefixes: MutableList<String> = ArrayList()

    /** How often a valid lease is renewed in the background (`RENEW_INTERVAL`). Default: 1 day. */
    public var renewInterval: Duration = LicensingConfig.DEFAULT_RENEW_INTERVAL.toKotlinDuration()

    /** How long a check waits for a lease when a license key has none usable (`FIRST_FETCH_TIMEOUT`). Default: 10 s. */
    public var firstFetchTimeout: Duration = LicensingConfig.DEFAULT_FIRST_FETCH_TIMEOUT.toKotlinDuration()

    /** An offline key "ends soon" when `exp − now ≤` this (`ENDING_SOON`). Default: 3 days. */
    public var endingSoon: Duration = LicensingConfig.DEFAULT_ENDING_SOON.toKotlinDuration()

    /** How long background renewals and `set` may wait for the server. Default: 30 s. */
    public var requestTimeout: Duration = LicensingConfig.DEFAULT_REQUEST_TIMEOUT.toKotlinDuration()

    /** Sets the lease server from a URL string, such as `https://licensing.example.com`. */
    public fun serverUrl(url: String) {
        serverUrl = URI.create(url)
    }

    /** Builds the check's settings with [block], starting from the current ones if [verifier] is set. */
    public fun verifier(block: VerifierConfigBuilder.() -> Unit) {
        verifier = verifier?.copy(block) ?: verifierConfig(block)
    }

    /**
     * Uses a built-in or your own [deployment]: its server URL, environment and public keys, accepting
     * [acceptedProducts].
     *
     * @throws IllegalArgumentException when the deployment has no server URL
     */
    public fun deployment(deployment: Deployment, vararg acceptedProducts: String) {
        serverUrl = requireNotNull(deployment.serverUrl()) { "the deployment has no server URL" }
        verifier = deployment.verifierConfig(*acceptedProducts)
    }

    /**
     * Sets [cacheDirectory] to the platform's cache directory for [appName], unless the variable [overrideVariable]
     * names another one (`LeaseCache.defaultDirectory`).
     */
    public fun defaultCacheDirectory(appName: String, overrideVariable: String) {
        cacheDirectory = LeaseCache.defaultDirectory(appName, overrideVariable)
    }

    /**
     * Adds the variables of each prefix `P`, most specific first: `P_LICENSE_LEASE` (source 1),
     * `P_LICENSE_LEASE_FILE` (source 2) and `P_LICENSE_KEY` (source 3).
     */
    public fun environmentPrefixes(vararg prefixes: String) {
        for (p in prefixes) {
            leaseVariables += p + "_LICENSE_LEASE"
            leaseFileVariables += p + "_LICENSE_LEASE_FILE"
            keyVariables += p + "_LICENSE_KEY"
        }
    }

    /** Adds variables holding an offline key (source 1). */
    public fun leaseVariables(vararg names: String) {
        leaseVariables += names
    }

    /** Adds variables naming a file that holds an offline key (source 2). */
    public fun leaseFileVariables(vararg names: String) {
        leaseFileVariables += names
    }

    /** Adds variables holding a license key (source 3). */
    public fun keyVariables(vararg names: String) {
        keyVariables += names
    }

    /** Adds accepted license key prefixes. */
    public fun keyPrefixes(vararg prefixes: String) {
        keyPrefixes += prefixes
    }

    internal fun from(config: LicensingConfig) {
        verifier = config.verifier()
        serverUrl = config.serverUrl()
        namespace = config.namespace()
        cacheDirectory = config.cacheDirectory()
        leaseVariables += config.leaseVariables()
        leaseFileVariables += config.leaseFileVariables()
        keyVariables += config.keyVariables()
        keyPrefixes += config.keyPrefixes()
        renewInterval = config.renewInterval().toKotlinDuration()
        firstFetchTimeout = config.firstFetchTimeout().toKotlinDuration()
        endingSoon = config.endingSoon().toKotlinDuration()
        requestTimeout = config.requestTimeout().toKotlinDuration()
    }

    internal fun buildConfig(): LicensingConfig = LicensingConfig.builder()
        .verifier(requireNotNull(verifier) { "verifier is required: call verifier { … } or deployment(…)" })
        .serverUrl(requireNotNull(serverUrl) { "serverUrl is required: set it, or call deployment(…)" })
        .namespace(requireNotNull(namespace) { "namespace is required" })
        .cacheDirectory(
            requireNotNull(cacheDirectory) { "cacheDirectory is required: set it, or call defaultCacheDirectory(…)" },
        )
        .leaseVariables(*leaseVariables.toTypedArray())
        .leaseFileVariables(*leaseFileVariables.toTypedArray())
        .keyVariables(*keyVariables.toTypedArray())
        .keyPrefixes(*keyPrefixes.toTypedArray())
        .renewInterval(renewInterval.toJavaDuration())
        .firstFetchTimeout(firstFetchTimeout.toJavaDuration())
        .endingSoon(endingSoon.toJavaDuration())
        .requestTimeout(requestTimeout.toJavaDuration())
        .build()
}

/**
 * Builds a [Licensing]: its [LicensingConfig] settings (inherited from [LicensingConfigBuilder]) and what it runs
 * with. Every runtime setting left `null` keeps the Java SDK's default.
 */
@OfflineLicensesDsl
public class LicensingBuilder internal constructor() : LicensingConfigBuilder() {
    /** Where keys from `licence set` are kept. Default: an empty `InMemoryKeyStore`. */
    public var keyStore: KeyStore? = null

    /** The clock. Default: the system clock in UTC. */
    public var clock: java.time.Clock? = null

    /** Where background renewals run. Default: one daemon thread that `close()` stops; yours is never shut down. */
    public var executor: Executor? = null

    /** The HTTP transport of the default client (an IDE's proxy settings, for example). Default: the JDK's. */
    public var transport: HttpTransport? = null

    /** The client, instead of one built from [serverUrl] and [transport]. */
    public var client: LeaseClient? = null

    /** Where the last-seen time is kept. Default: `<cacheDirectory>/last-seen-<namespace>`. */
    public var lastSeen: LastSeen? = null

    /** How environment variables are read: name → value, or `null` when unset. Default: `System.getenv`. */
    public var environment: ((name: String) -> String?)? = null

    /** Reads environment variables from [variables] only, instead of the process environment (tests, plugins). */
    public fun environment(variables: Map<String, String>) {
        environment = variables::get
    }

    /** Uses a `kotlin.time.Clock`, such as one a test moves by hand. */
    @ExperimentalTime
    public fun clock(clock: Clock) {
        this.clock = clock.asJavaClock()
    }

    internal fun build(): Licensing {
        val builder = Licensing.builder(buildConfig())
        keyStore?.let(builder::keyStore)
        clock?.let(builder::clock)
        executor?.let(builder::executor)
        transport?.let(builder::transport)
        client?.let(builder::client)
        lastSeen?.let(builder::lastSeen)
        environment?.let { read -> builder.environment { name -> read(name) } }
        return builder.build()
    }
}

/**
 * Builds a [LicensingConfig].
 *
 * ```kotlin
 * val config = licensingConfig {
 *     deployment(Deployments.get("sandbox"), "all", "review")
 *     namespace = "review"
 *     defaultCacheDirectory("acme", "ACME_CACHE")
 *     environmentPrefixes("ACME_REVIEW", "ACME")
 *     keyPrefixes("ACME-ALL-", "ACME-REVIEW-")
 * }
 * ```
 *
 * @throws IllegalArgumentException when a required setting is missing or a value is out of range
 */
public fun licensingConfig(block: LicensingConfigBuilder.() -> Unit): LicensingConfig =
    LicensingConfigBuilder().apply(block).buildConfig()

/** A copy of these settings with the changes [block] makes; lists start with the current values. */
public fun LicensingConfig.copy(block: LicensingConfigBuilder.() -> Unit): LicensingConfig =
    LicensingConfigBuilder().apply { from(this@copy) }.apply(block).buildConfig()

/**
 * Builds a [Licensing] from settings and runtime options in one block. Close it when done (`use { }`).
 *
 * ```kotlin
 * licensing {
 *     deployment(Deployments.get("sandbox"), "all", "review")
 *     namespace = "review"
 *     defaultCacheDirectory("acme", "ACME_CACHE")
 *     environmentPrefixes("ACME")
 *     keyStore = FileKeyStore.single(configDir.resolve("license-key"))
 * }.use { licensing ->
 *     val status = licensing.check()
 *     if ("review" !in status) exitProcess(3)
 * }
 * ```
 *
 * @throws IllegalArgumentException when a required setting is missing or a value is out of range
 */
public fun licensing(block: LicensingBuilder.() -> Unit): Licensing = LicensingBuilder().apply(block).build()

/**
 * Builds a [Licensing] with [config], and the runtime options (and any changes to the settings) [block] gives.
 *
 * @throws IllegalArgumentException when [block] makes a setting invalid
 */
public fun licensing(config: LicensingConfig, block: LicensingBuilder.() -> Unit = {}): Licensing =
    LicensingBuilder().apply { from(config) }.apply(block).build()

// ------------------------------------------------------------------------------------------------------ licensing

/**
 * Waits at most [timeout] for background renewals to finish, such as before the process exits
 * (`LicensingConfig.DEFAULT_EXIT_WAIT`, 2 s).
 *
 * @return `true` when none is running any more
 */
public fun Licensing.awaitIdle(timeout: Duration): Boolean = awaitIdle(timeout.toJavaDuration())

/** The first license that passed; `null` when none did. */
public fun LicenseStatus.licenseOrNull(): LicenseStatus.License? = licenses().firstOrNull()

/** The lease of the first license that passed; `null` when none did. */
public fun LicenseStatus.leaseOrNull(): Lease? = licenses().firstOrNull()?.lease()

/** Whether a license that passed grants [product]: `if ("review" in status) …`. */
public operator fun LicenseStatus.contains(product: String): Boolean = product in products()

/** The renewed lease when the server issued one that passed the check; `null` otherwise. */
public fun RenewalResult.leaseOrNull(): Lease? = check()?.leaseOrNull()

/** The cache entry of [licenseKey]; `null` when there is no file or it can't be read. */
public fun LeaseCache.readOrNull(licenseKey: String): CacheEntry? = read(licenseKey).orElse(null)

/** The last time a check passed; `null` when none is recorded. */
public fun LastSeen.readOrNull(): Instant? = read().orElse(null)
