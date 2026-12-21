/**
 * Offline keys for Polar.sh license keys: the Java SDK of
 * <a href="https://github.com/kurkik/polar-offline-licenses">polar-offline-licenses</a>.
 *
 * <p>Three layers; use only the ones you need:
 * <ul>
 *   <li><b>verify</b>, no network, no disk: {@link io.github.kurkik.offlinelicenses.Verifier} checks an offline key or
 *       lease against a {@link io.github.kurkik.offlinelicenses.VerifierConfig} and returns a
 *       {@link io.github.kurkik.offlinelicenses.VerificationResult}: the {@link io.github.kurkik.offlinelicenses.Lease}
 *       or the {@link io.github.kurkik.offlinelicenses.Reason} it was refused;</li>
 *   <li><b>client</b>, network: {@link io.github.kurkik.offlinelicenses.LeaseClient} asks the server for a lease
 *       ({@code POST /v1/lease}) and reads {@code GET /v1/info};</li>
 *   <li><b>licensing</b>, network and disk: {@link io.github.kurkik.offlinelicenses.Licensing} finds keys in the
 *       documented order, caches leases in a {@link io.github.kurkik.offlinelicenses.LeaseCache}, renews them in the
 *       background, and records {@link io.github.kurkik.offlinelicenses.LastSeen}.</li>
 * </ul>
 *
 * <p>The deployments this repository runs are built in: {@link io.github.kurkik.offlinelicenses.Deployments}.
 *
 * <p>The behaviour is specified in {@code docs/validating.md} of the repository; every SDK passes the same test
 * vectors. Nothing here is specific to one product: public keys, environment, products, server URL, variable names and
 * the cache directory are all settings. Unless a parameter says otherwise, {@code null} is not accepted.
 */
package io.github.kurkik.offlinelicenses;
