package io.github.kurkik.offlinelicenses.kotlin

import io.github.kurkik.offlinelicenses.Reason
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/** kotlin.time interop: Instant overloads, the Clock adapter, Duration helpers. */
@OptIn(ExperimentalTime::class)
class TimeTest {
    private val signer = TestSigner()
    private val iat = 1_798_758_000L
    private val token = signer.lease(iat, 10 * 86_400L)
    private val verifier = io.github.kurkik.offlinelicenses.Verifier(signer.config())

    @Test
    fun verifyWithKotlinInstants() {
        val now = Instant.fromEpochSeconds(iat + 3600)
        assertNotNull(verifier.verify(token, now).leaseOrNull())
        assertEquals(Reason.CLOCK_SET_BACK, verifier.verify(token, now, lastSeen = now + 1.days).reasonOrNull())
        assertEquals(Reason.EXPIRED, verifier.verify(token, Instant.fromEpochSeconds(iat) + 11.days).reasonOrNull())
    }

    @Test
    fun durations() {
        val lease = assertNotNull(verifier.verify(token, java.time.Instant.ofEpochSecond(iat)).leaseOrNull())
        val at = java.time.Instant.ofEpochSecond(iat)
        assertEquals(10.days, lease.timeLeft(at))
        assertEquals((-1).hours, lease.timeLeft(at.plusSeconds(10 * 86_400L + 3600)))
        assertTrue(lease.endsWithin(at, 10.days))
        assertTrue(!lease.endsWithin(at, 9.days))
    }

    @Test
    fun clockAdapter() {
        var t = Instant.fromEpochSeconds(iat)
        val kotlinClock = object : Clock {
            override fun now(): Instant = t
        }
        val clock = kotlinClock.asJavaClock()
        assertEquals(java.time.Instant.ofEpochSecond(iat), clock.instant())
        t += 1.hours
        assertEquals(java.time.Instant.ofEpochSecond(iat + 3600), clock.instant())
        assertEquals(ZoneId.of("Europe/Berlin"), clock.withZone(ZoneId.of("Europe/Berlin")).zone)
        assertEquals(clock.instant(), clock.withZone(ZoneId.of("Europe/Berlin")).instant())
    }
}
