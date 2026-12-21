package io.github.kurkik.offlinelicenses;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kurkik.offlinelicenses.internal.Json;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;

/** Every case of {@code sdk/testdata/vectors.json}, read at test time (never copied). */
@SuppressWarnings("unchecked")
class VectorsTest {
    static final Path FILE = Paths.get("..", "testdata", "vectors.json");
    static final Map<String, Object> VECTORS;

    static {
        try {
            VECTORS = (Map<String, Object>) Json.parse(Files.readString(FILE, StandardCharsets.UTF_8));
        } catch (IOException | Json.ParseException e) {
            throw new IllegalStateException("cannot read " + FILE.toAbsolutePath(), e);
        }
    }

    @Test
    void formatAndReasonOrder() {
        assertEquals(1L, VECTORS.get("format"));
        List<String> codes = Arrays.stream(Reason.values()).map(Reason::code).collect(Collectors.toList());
        assertEquals(VECTORS.get("reasons"), codes, "Reason constants are in the documented order");
        assertEquals(Duration.ofSeconds((Long) VECTORS.get("clock_skew_seconds")), VerifierConfig.DEFAULT_CLOCK_SKEW);
    }

    @TestFactory
    Stream<DynamicTest> verify() {
        Map<String, String> keys = (Map<String, String>) VECTORS.get("public_keys");
        Duration skew = Duration.ofSeconds((Long) VECTORS.get("clock_skew_seconds"));
        List<Map<String, Object>> cases = (List<Map<String, Object>>) VECTORS.get("verify");
        assertTrue(cases.size() >= 49);
        return cases.stream().map(c -> DynamicTest.dynamicTest((String) c.get("name"), () -> {
            VerifierConfig config = VerifierConfig.builder()
                    .publicKeys(keys)
                    .environment((String) c.get("env"))
                    .acceptedProducts((List<String>) c.get("accepted_products"))
                    .clockSkew(skew)
                    .build();
            Instant now = Instant.ofEpochSecond((Long) c.get("now"));
            Instant lastSeen = c.get("last_seen") == null ? null : Instant.ofEpochSecond((Long) c.get("last_seen"));
            VerificationResult result = new Verifier(config).verify((String) c.get("token"), now, lastSeen);
            Map<String, Object> expected = (Map<String, Object>) c.get("expected");
            if (Boolean.TRUE.equals(expected.get("valid"))) {
                VerificationResult.Valid valid = assertInstanceOf(VerificationResult.Valid.class, result,
                        () -> c.get("name") + ": " + result);
                Lease lease = valid.lease();
                Map<String, Object> claims = (Map<String, Object>) expected.get("lease");
                assertEquals(claims, lease.claims());
                assertEquals(1, lease.version());
                assertEquals(claims.get("env"), lease.env());
                assertEquals(claims.get("lic"), lease.lic());
                assertEquals(claims.get("products"), lease.products());
                assertEquals(claims.get("basis"), lease.basis());
                assertEquals(claims.get("iat"), lease.iat());
                assertEquals(claims.get("exp"), lease.exp());
                Map<String, Object> holder = (Map<String, Object>) claims.get("holder");
                assertEquals(holder.get("name"), lease.holder().name());
                assertEquals(holder.get("email_masked"), lease.holder().emailMasked());
                assertEquals(expected.get("holder_text"), lease.holderText());
                assertEquals(io.github.kurkik.offlinelicenses.internal.Text.trim((String) c.get("token")), lease.token());
            } else {
                VerificationResult.Invalid invalid = assertInstanceOf(VerificationResult.Invalid.class, result,
                        () -> c.get("name") + ": " + result);
                assertEquals(expected.get("reason"), invalid.reason().code(), (String) c.get("name"));
            }
        }));
    }

    @TestFactory
    Stream<DynamicTest> holderLine() {
        Map<String, Object> section = (Map<String, Object>) VECTORS.get("holder_line");
        List<Map<String, Object>> cases = (List<Map<String, Object>>) section.get("cases");
        return cases.stream().map(c -> DynamicTest.dynamicTest("holder " + c.get("holder") + " -> \"" + c.get("text") + "\"", () -> {
            Map<String, Object> h = (Map<String, Object>) c.get("holder");
            Holder holder = new Holder((String) h.get("name"), (String) h.get("email_masked"));
            assertEquals(c.get("text"), HolderLine.holderText(holder));
            assertEquals(c.get("text"), holder.text());
        }));
    }

    @Test
    void cacheFiles(@TempDir Path dir) throws Exception {
        Map<String, Object> cache = (Map<String, Object>) VECTORS.get("cache");
        String namespace = (String) cache.get("namespace");
        String key = (String) cache.get("key");
        assertEquals(cache.get("sha256_hex"), LeaseCache.keyHash(key));
        assertEquals(cache.get("file_name"), LeaseCache.fileName(namespace, key));
        LeaseCache leaseCache = new LeaseCache(dir, namespace);
        assertEquals(dir.resolve((String) cache.get("file_name")), leaseCache.file(key));

        // Another SDK's file is read the same way.
        Map<String, Object> content = (Map<String, Object>) cache.get("file_content");
        Files.writeString(leaseCache.file(key), Json.write(content));
        CacheEntry entry = leaseCache.read(key).orElseThrow();
        assertEquals(content.get("lease"), entry.lease());
        assertEquals(content.get("renewal_attempted_at"), entry.renewalAttemptedAt());
        assertEquals(content.get("last_result"), entry.lastResult().code());

        // And this SDK writes the same content.
        leaseCache.write(key, entry);
        assertEquals(content, Json.parse(Files.readString(leaseCache.file(key))));

        // The cached lease is a valid lease for the vectors' keys.
        Map<String, String> keys = (Map<String, String>) VECTORS.get("public_keys");
        Verifier verifier = new Verifier(VerifierConfig.builder().publicKeys(keys).environment("test")
                .acceptedProducts("all").build());
        assertTrue(verifier.verify(entry.lease(), Instant.ofEpochSecond(1798761600L)).valid());

        // The last-seen file.
        assertEquals(cache.get("last_seen_file_name"), LastSeen.fileName(namespace));
        LastSeen lastSeen = new LastSeen(dir, namespace);
        String lastSeenContent = (String) cache.get("last_seen_file_content");
        assertTrue(lastSeen.record(Instant.ofEpochSecond(Long.parseLong(lastSeenContent.trim()))));
        assertEquals(lastSeenContent, Files.readString(dir.resolve((String) cache.get("last_seen_file_name"))));
        assertEquals(Instant.ofEpochSecond(Long.parseLong(lastSeenContent.trim())), lastSeen.read().orElseThrow());
    }
}
