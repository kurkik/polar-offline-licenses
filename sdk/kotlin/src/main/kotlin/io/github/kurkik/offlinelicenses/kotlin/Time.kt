package io.github.kurkik.offlinelicenses.kotlin

import io.github.kurkik.offlinelicenses.VerificationResult
import io.github.kurkik.offlinelicenses.Verifier
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.time.Clock
import kotlin.time.ExperimentalTime
import kotlin.time.Instant
import kotlin.time.toJavaInstant

// kotlin.time.Instant and kotlin.time.Clock are still experimental in Kotlin 2.2, so these functions are too: callers
// opt in with @OptIn(ExperimentalTime::class). Everything else in this SDK uses java.time.Instant.

/**
 * Checks [token] at [now], with [lastSeen] (the last time a check passed) to catch a clock set back.
 * Never throws for bad input.
 */
@ExperimentalTime
public fun Verifier.verify(token: String, now: Instant, lastSeen: Instant? = null): VerificationResult =
    verify(token, now.toJavaInstant(), lastSeen?.toJavaInstant())

/**
 * This clock as a `java.time.Clock` in [zone], for [LicensingBuilder.clock] and other Java APIs. A test can pass its
 * own `kotlin.time.Clock` that it moves by hand.
 */
@ExperimentalTime
public fun Clock.asJavaClock(zone: ZoneId = ZoneOffset.UTC): java.time.Clock = KotlinClock(this, zone)

@ExperimentalTime
private class KotlinClock(private val clock: Clock, private val zone: ZoneId) : java.time.Clock() {
    override fun getZone(): ZoneId = zone

    override fun withZone(zone: ZoneId): java.time.Clock = KotlinClock(clock, zone)

    override fun instant(): java.time.Instant = clock.now().toJavaInstant()

    override fun equals(other: Any?): Boolean = other is KotlinClock && other.clock == clock && other.zone == zone

    override fun hashCode(): Int = clock.hashCode() * 31 + zone.hashCode()

    override fun toString(): String = "KotlinClock[$clock, $zone]"
}
