package io.github.kurkik.offlinelicenses;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The claims of an offline key or lease whose signature verified ({@code docs/offline-key-format.md}).
 *
 * @param version the format version, {@code v}; 1 for every lease this SDK returns
 * @param env the environment the lease was issued in
 * @param lic Polar's id of the license key (never the key itself)
 * @param products the product codes the lease unlocks
 * @param holder who the lease was issued to
 * @param basis why {@code exp} is what it is, such as {@code renewing} or {@code trial}; any string is accepted
 * @param iat issued at, Unix seconds, by the server's clock
 * @param exp expiry, Unix seconds: not valid at or after this time
 * @param token the compact JWS this lease was read from, trimmed
 * @param claims every claim of the payload, including ones this SDK doesn't know, as parsed JSON: maps, lists,
 *     strings, {@code Long} or {@code BigDecimal} numbers, booleans and nulls
 */
public record Lease(
        int version,
        String env,
        String lic,
        List<String> products,
        Holder holder,
        String basis,
        long iat,
        long exp,
        String token,
        Map<String, Object> claims) {

    /**
     * Copies the lists and maps.
     *
     * @param version the format version
     * @param env the environment
     * @param lic the license key id
     * @param products the product codes
     * @param holder the holder
     * @param basis the basis
     * @param iat issued at
     * @param exp expiry
     * @param token the compact JWS
     * @param claims every claim
     */
    public Lease {
        Objects.requireNonNull(env, "env");
        Objects.requireNonNull(lic, "lic");
        products = List.copyOf(products);
        Objects.requireNonNull(holder, "holder");
        Objects.requireNonNull(basis, "basis");
        Objects.requireNonNull(token, "token");
        claims = java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(claims));
    }

    /**
     * {@link #iat} as an instant.
     *
     * @return when the lease was issued
     */
    public Instant issuedAt() {
        return Instant.ofEpochSecond(iat);
    }

    /**
     * {@link #exp} as an instant.
     *
     * @return the first instant the lease is no longer valid
     */
    public Instant expiresAt() {
        return Instant.ofEpochSecond(exp);
    }

    /**
     * Whether the lease ends within {@code period} of {@code now}: {@code exp - now <= period}. Used for the "offline
     * key ends on …" note ({@code ENDING_SOON}, 3 days by default).
     *
     * @param now the current time
     * @param period how close to {@code exp} counts as soon
     * @return true if the lease ends soon (or has ended)
     */
    public boolean endsWithin(Instant now, Duration period) {
        return exp - now.getEpochSecond() <= period.getSeconds();
    }

    /**
     * Whether the lease names a product.
     *
     * @param product a product code
     * @return true if {@link #products} contains it
     */
    public boolean grants(String product) {
        return products.contains(product);
    }

    /**
     * The holder text, see {@link Holder#text()}.
     *
     * @return the holder text
     */
    public String holderText() {
        return holder.text();
    }

    @Override
    public String toString() {
        // The token is not secret, but it is long; the claims are what people need to see.
        return "Lease" + claims;
    }
}
