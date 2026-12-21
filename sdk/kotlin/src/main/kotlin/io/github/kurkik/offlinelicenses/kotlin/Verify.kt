package io.github.kurkik.offlinelicenses.kotlin

import io.github.kurkik.offlinelicenses.Deployment
import io.github.kurkik.offlinelicenses.HolderLine
import io.github.kurkik.offlinelicenses.Lease
import io.github.kurkik.offlinelicenses.Reason
import io.github.kurkik.offlinelicenses.VerificationResult
import io.github.kurkik.offlinelicenses.Verifier
import io.github.kurkik.offlinelicenses.VerifierConfig
import java.time.Instant
import java.time.ZoneId
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration
import kotlin.time.toKotlinDuration

/** Marks the builders of this SDK, so that an inner block can't call an outer builder by accident. */
@DslMarker
@Target(AnnotationTarget.CLASS)
public annotation class OfflineLicensesDsl

/**
 * Builds a [VerifierConfig]: the settings of the check in docs/validating.md.
 *
 * ```kotlin
 * val config = verifierConfig {
 *     deployment(Deployments.get("sandbox"))   // environment and public keys
 *     acceptedProducts("all", "review")
 * }
 * ```
 *
 * Get one from [verifierConfig], [verifier], [LicensingConfigBuilder.verifier] or [VerifierConfig.copy].
 */
@OfflineLicensesDsl
public class VerifierConfigBuilder internal constructor() {
    /** Trusted public keys: `kid` → raw 32-byte Ed25519 key, unpadded base64url. Empty: every lease is `unknown_key`. */
    public val publicKeys: MutableMap<String, String> = LinkedHashMap()

    /** Products this product accepts; a lease must grant at least one of them. At least one is required. */
    public val acceptedProducts: MutableSet<String> = LinkedHashSet()

    /** The environment leases must be issued for (`ENV`), such as `sandbox` or `production`. Required. */
    public var environment: String? = null

    /** How far the clock may be off (`CLOCK_SKEW`). Default: 5 minutes. Must not be negative. */
    public var clockSkew: Duration = VerifierConfig.DEFAULT_CLOCK_SKEW.toKotlinDuration()

    /** Trusts [rawBase64Url], a raw 32-byte Ed25519 public key in unpadded base64url, under [kid]. */
    public fun publicKey(kid: String, rawBase64Url: String) {
        publicKeys[kid] = rawBase64Url
    }

    /** Trusts every `kid` → key of [keys]. */
    public fun publicKeys(keys: Map<String, String>) {
        publicKeys.putAll(keys)
    }

    /** Trusts the keys of [spec], `kid:key` pairs separated by commas (the format of `POL_IT_PUBLIC_KEYS`). */
    public fun publicKeys(spec: String) {
        publicKeys.putAll(VerifierConfig.parsePublicKeys(spec))
    }

    /** Accepts [products] too. */
    public fun acceptedProducts(vararg products: String) {
        acceptedProducts.addAll(products)
    }

    /** Accepts [products] too. */
    public fun acceptedProducts(products: Iterable<String>) {
        acceptedProducts.addAll(products)
    }

    /** Uses the [deployment]'s environment and trusts its public keys. */
    public fun deployment(deployment: Deployment) {
        environment = deployment.env()
        publicKeys.putAll(deployment.publicKeys())
    }

    internal fun from(config: VerifierConfig) {
        publicKeys.putAll(config.publicKeys())
        acceptedProducts.addAll(config.acceptedProducts())
        environment = config.environment()
        clockSkew = config.clockSkew().toKotlinDuration()
    }

    internal fun build(): VerifierConfig {
        val env = requireNotNull(environment) { "environment is required: set it, or call deployment(…)" }
        return VerifierConfig.builder()
            .publicKeys(publicKeys)
            .environment(env)
            .acceptedProducts(acceptedProducts)
            .clockSkew(clockSkew.toJavaDuration())
            .build()
    }
}

/**
 * Builds a [VerifierConfig].
 *
 * @throws IllegalArgumentException when [VerifierConfigBuilder.environment] is unset, no product is accepted, a
 *   public key is not a raw Ed25519 key, or the clock skew is negative
 */
public fun verifierConfig(block: VerifierConfigBuilder.() -> Unit): VerifierConfig =
    VerifierConfigBuilder().apply(block).build()

/**
 * Builds a [Verifier] from the settings [block] gives.
 *
 * ```kotlin
 * val verifier = verifier {
 *     publicKey("acme-2027-01", "<raw key, base64url>")
 *     environment = "production"
 *     acceptedProducts("all", "review")
 * }
 * ```
 *
 * @throws IllegalArgumentException as [verifierConfig] does
 */
public fun verifier(block: VerifierConfigBuilder.() -> Unit): Verifier = Verifier(verifierConfig(block))

/** A copy of these settings with the changes [block] makes; collections start with the current values. */
public fun VerifierConfig.copy(block: VerifierConfigBuilder.() -> Unit): VerifierConfig =
    VerifierConfigBuilder().apply { from(this@copy) }.apply(block).build()

/** A [Verifier] for this deployment's environment and public keys, accepting [acceptedProducts]. */
public fun Deployment.verifier(vararg acceptedProducts: String): Verifier =
    Verifier(verifierConfig(*acceptedProducts))

// ------------------------------------------------------------------------------------------------------ the check

/**
 * Checks [token] now, by the system clock, without a last-seen time. Use the member `verify(token, now, lastSeen)` to
 * pass your own clock or catch a clock set back. Never throws for bad input.
 */
public fun Verifier.verify(token: String): VerificationResult = verify(token, Instant.now())

/** The lease when the check passed; `null` otherwise. */
public fun VerificationResult.leaseOrNull(): Lease? = (this as? VerificationResult.Valid)?.lease()

/**
 * The lease when its signature was verified, even if a later step failed (`expired`, `no_accepted_product`, …), to
 * show who it belongs to or what it grants; `null` when the check stopped before that.
 */
public fun VerificationResult.signedLeaseOrNull(): Lease? = when (this) {
    is VerificationResult.Valid -> lease()
    is VerificationResult.Invalid -> lease()
}

/** Why the check failed; `null` when it passed. */
public fun VerificationResult.reasonOrNull(): Reason? = (this as? VerificationResult.Invalid)?.reason()

/** Runs [action] with the lease when the check passed, and returns this result. */
public inline fun VerificationResult.onValid(action: (lease: Lease) -> Unit): VerificationResult {
    if (this is VerificationResult.Valid) action(lease())
    return this
}

/** Runs [action] with the reason, and the lease if it was signed, when the check failed; returns this result. */
public inline fun VerificationResult.onInvalid(action: (reason: Reason, lease: Lease?) -> Unit): VerificationResult {
    if (this is VerificationResult.Invalid) action(reason(), lease())
    return this
}

// ---------------------------------------------------------------------------------------------------------- lease

/** The time from [now] until the lease expires; negative once it has. Whole seconds, like `exp`. */
public fun Lease.timeLeft(now: Instant): Duration = (exp() - now.epochSecond).seconds

/** Whether the lease expires within [period] of [now] (`exp − now ≤ period`): "ends soon" with `ENDING_SOON`. */
public fun Lease.endsWithin(now: Instant, period: Duration): Boolean = endsWithin(now, period.toJavaDuration())

/**
 * The holder line products print, such as `Licensed to Jane D. (j•••@example.com) · Acme Review · offline until 2027-01-01`,
 * with the expiry date in [zone].
 */
public fun Lease.holderLine(productName: String, zone: ZoneId = ZoneId.systemDefault()): String =
    HolderLine.format(this, productName, zone)
