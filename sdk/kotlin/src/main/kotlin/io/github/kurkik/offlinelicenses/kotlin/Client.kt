package io.github.kurkik.offlinelicenses.kotlin

import io.github.kurkik.offlinelicenses.HttpTransport
import io.github.kurkik.offlinelicenses.LeaseClient
import io.github.kurkik.offlinelicenses.LeaseResponse
import java.net.URI
import kotlin.time.Duration
import kotlin.time.toJavaDuration
import kotlin.time.toKotlinDuration

/**
 * A [LeaseClient] for the server at [serverUrl], such as `https://licensing.example.com`.
 *
 * ```kotlin
 * val client = LeaseClient(Deployments.get("sandbox").serverUrl().toString())
 * when (val answer = client.requestLease(key, offline = true)) {
 *     is LeaseResponse.Issued -> save(answer.lease())
 *     is LeaseResponse.NoAccess -> println("no active license")
 *     is LeaseResponse.Rejected -> println("refused: ${answer.error()}")
 *     is LeaseResponse.Unavailable -> println("try again later")
 * }
 * ```
 *
 * @param transport how requests are sent; default: the JDK's `HttpClient`
 * @param timeout how long one request may take, unless a call gives its own
 */
public fun LeaseClient(
    serverUrl: String,
    transport: HttpTransport = HttpTransport.jdk(),
    timeout: Duration = LeaseClient.DEFAULT_TIMEOUT.toKotlinDuration(),
): LeaseClient = LeaseClient(URI.create(serverUrl), transport, timeout.toJavaDuration())

/**
 * Asks the server for a lease of [licenseKey]: `POST /v1/lease`. An [offline] lease is the long-lived offline key.
 * Never throws: every outcome is a [LeaseResponse].
 *
 * @param timeout how long this request may take
 */
public fun LeaseClient.requestLease(licenseKey: String, offline: Boolean, timeout: Duration): LeaseResponse =
    requestLease(licenseKey, offline, timeout.toJavaDuration())
