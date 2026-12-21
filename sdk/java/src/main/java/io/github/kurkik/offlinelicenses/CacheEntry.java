package io.github.kurkik.offlinelicenses;

import io.github.kurkik.offlinelicenses.internal.Json;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * The content of a lease file ({@code docs/validating.md}, "Caching"):
 * <pre>{@code { "format": 1, "lease": "<jws>", "renewal_attempted_at": 1798675200, "last_result": "issued" }}</pre>
 *
 * @param lease the cached lease, or {@code null} (after a {@code 403}, or before the first {@code 200})
 * @param renewalAttemptedAt when the last renewal was attempted, Unix seconds; 0 means never, so the next run renews
 * @param lastResult what the server answered last, or {@code null} if unknown
 */
public record CacheEntry(String lease, long renewalAttemptedAt, LastResult lastResult) {

    /** The {@code format} this SDK reads and writes. */
    public static final int FORMAT = 1;

    /** An entry with no lease, never attempted. */
    public static final CacheEntry EMPTY = new CacheEntry(null, 0, null);

    /**
     * The lease, if any.
     *
     * @return the lease
     */
    public Optional<String> leaseIfPresent() {
        return Optional.ofNullable(lease);
    }

    /**
     * {@link #renewalAttemptedAt} as an instant.
     *
     * @return when the last renewal was attempted ({@link Instant#EPOCH} if never)
     */
    public Instant renewalAttempted() {
        return Instant.ofEpochSecond(renewalAttemptedAt);
    }

    /**
     * A copy with another attempt time.
     *
     * @param at the attempt time
     * @return the copy
     */
    public CacheEntry withRenewalAttemptedAt(Instant at) {
        return new CacheEntry(lease, at.getEpochSecond(), lastResult);
    }

    /**
     * The file content. Unknown fields read earlier are not kept: the SDK owns the file.
     *
     * @return the JSON text
     */
    public String toJson() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("format", (long) FORMAT);
        if (lease != null) {
            m.put("lease", lease);
        }
        m.put("renewal_attempted_at", renewalAttemptedAt);
        if (lastResult != null) {
            m.put("last_result", lastResult.code());
        }
        return Json.write(m);
    }

    /**
     * Reads file content. Unknown fields are ignored; a field of the wrong type is treated as absent.
     *
     * @param json the file content
     * @return the entry, or empty if the text is not a JSON object of format 1
     */
    public static Optional<CacheEntry> parse(String json) {
        Map<String, Object> m = Json.parseObject(json);
        if (m == null) {
            return Optional.empty();
        }
        Long format = Json.safeInteger(m.get("format"));
        if (format == null || format != FORMAT) {
            return Optional.empty();
        }
        Object lease = m.get("lease");
        Long attempted = Json.safeInteger(m.get("renewal_attempted_at"));
        Object result = m.get("last_result");
        return Optional.of(new CacheEntry(
                lease instanceof String && !((String) lease).isEmpty() ? (String) lease : null,
                attempted == null ? 0 : attempted,
                result instanceof String ? LastResult.fromCode((String) result).orElse(null) : null));
    }

    @Override
    public String toString() {
        return "CacheEntry[lease=" + (lease == null ? "none" : "present") + ", renewalAttemptedAt=" + renewalAttemptedAt
                + ", lastResult=" + lastResult + "]";
    }
}
