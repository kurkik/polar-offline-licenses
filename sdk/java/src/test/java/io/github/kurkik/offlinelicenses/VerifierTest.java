package io.github.kurkik.offlinelicenses;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** docs/validating.md, Tests: each check step rejects on its own; unknown claims are ignored. */
class VerifierTest {
    static final long NOW = 1_798_761_600L;
    final TestSigner signer = new TestSigner("unit-1");
    final Verifier verifier = new Verifier(signer.config());

    private Reason reason(String token) {
        return reason(token, null);
    }

    private Reason reason(String token, Long lastSeen) {
        VerificationResult r = verifier.verify(token, Instant.ofEpochSecond(NOW),
                lastSeen == null ? null : Instant.ofEpochSecond(lastSeen));
        return r instanceof VerificationResult.Invalid ? ((VerificationResult.Invalid) r).reason() : null;
    }

    private Map<String, Object> claims() {
        return TestSigner.claims(NOW - 3600, 15 * 86400);
    }

    @Test
    void validLease() {
        String token = signer.sign(claims());
        VerificationResult r = verifier.verify(token, Instant.ofEpochSecond(NOW));
        Lease lease = assertInstanceOf(VerificationResult.Valid.class, r).lease();
        assertEquals("Jane D. (j•••@example.com)", lease.holderText());
        assertEquals(List.of("all"), lease.products());
        assertEquals(Instant.ofEpochSecond(NOW - 3600), lease.issuedAt());
        assertTrue(lease.grants("all"));
        assertEquals(lease, r.leaseIfSigned().orElseThrow());
    }

    @Test
    void wrongAlgorithm() {
        Map<String, Object> h = TestSigner.header(signer.kid);
        h.put("alg", "ES256");
        assertEquals(Reason.UNSUPPORTED_ALGORITHM, reason(signer.sign(h, claims())));
    }

    @Test
    void unknownKid() {
        assertEquals(Reason.UNKNOWN_KEY, reason(signer.sign(TestSigner.header("other"), claims())));
        Map<String, Object> h = TestSigner.header(signer.kid);
        h.put("kid", 7L);
        assertEquals(Reason.UNKNOWN_KEY, reason(signer.sign(h, claims())));
    }

    @Test
    void badSignature() {
        String token = signer.sign(claims());
        String other = new TestSigner(signer.kid).sign(claims());
        String[] p = token.split("\\.");
        String[] q = other.split("\\.");
        assertEquals(Reason.BAD_SIGNATURE, reason(p[0] + "." + p[1] + "." + q[2]));
        assertEquals(Reason.BAD_SIGNATURE, reason(p[0] + "." + p[1] + "." + p[2].substring(0, 40)));
    }

    @Test
    void unsupportedVersion() {
        Map<String, Object> c = claims();
        c.put("v", 2L);
        assertEquals(Reason.UNSUPPORTED_VERSION, reason(signer.sign(c)));
        c.remove("v");
        assertEquals(Reason.UNSUPPORTED_VERSION, reason(signer.sign(c)));
        // v is checked before the other claims' types.
        c.put("v", "1");
        c.put("exp", "soon");
        assertEquals(Reason.UNSUPPORTED_VERSION, reason(signer.sign(c)));
    }

    @Test
    void wrongEnvironment() {
        Map<String, Object> c = claims();
        c.put("env", "production");
        VerificationResult r = verifier.verify(signer.sign(c), Instant.ofEpochSecond(NOW));
        VerificationResult.Invalid invalid = assertInstanceOf(VerificationResult.Invalid.class, r);
        assertEquals(Reason.WRONG_ENVIRONMENT, invalid.reason());
        assertEquals("production", invalid.lease().env(), "the signed lease is still reported");
    }

    @Test
    void noAcceptedProduct() {
        Map<String, Object> c = claims();
        c.put("products", List.of("cli"));
        assertEquals(Reason.NO_ACCEPTED_PRODUCT, reason(signer.sign(c)));
        c.put("products", List.of());
        assertEquals(Reason.NO_ACCEPTED_PRODUCT, reason(signer.sign(c)));
    }

    @Test
    void issuedInFuture() {
        Map<String, Object> c = claims();
        c.put("iat", NOW + 300);
        assertNull(reason(signer.sign(c)));
        c.put("iat", NOW + 301);
        assertEquals(Reason.ISSUED_IN_FUTURE, reason(signer.sign(c)));
    }

    @Test
    void clockSetBack() {
        String token = signer.sign(claims());
        assertNull(reason(token, NOW + 300));
        assertEquals(Reason.CLOCK_SET_BACK, reason(token, NOW + 301));
    }

    @Test
    void expired() {
        Map<String, Object> c = claims();
        c.put("exp", NOW + 1);
        assertNull(reason(signer.sign(c)));
        c.put("exp", NOW);
        assertEquals(Reason.EXPIRED, reason(signer.sign(c)));
    }

    @Test
    void unknownClaimsAndHeaderFieldsIgnored() {
        Map<String, Object> h = TestSigner.header(signer.kid);
        h.put("x5u", "https://example.invalid");
        h.put("typ", "anything");
        Map<String, Object> c = claims();
        c.put("seats", 5L);
        c.put("basis", "future_basis");
        Lease lease = assertInstanceOf(VerificationResult.Valid.class,
                verifier.verify(signer.sign(h, c), Instant.ofEpochSecond(NOW))).lease();
        assertEquals(5L, lease.claims().get("seats"));
        assertEquals("future_basis", lease.basis());
    }

    @Test
    void integersFollowJavaScript() {
        Map<String, Object> c = claims();
        String json = io.github.kurkik.offlinelicenses.internal.Json.write(c)
                .replace("\"v\":1", "\"v\":1.0")
                .replace("\"iat\":" + (NOW - 3600), "\"iat\":" + (NOW - 3600) + ".0");
        String token = signer.signRaw(io.github.kurkik.offlinelicenses.internal.Json.write(TestSigner.header(signer.kid)), json);
        assertNull(reason(token), "1.0 is the integer 1, as in JavaScript");
        String fraction = signer.signRaw(io.github.kurkik.offlinelicenses.internal.Json.write(TestSigner.header(signer.kid)),
                json.replace("\"exp\":", "\"exp\":0.5+").replace("0.5+", "1.5,\"x\":"));
        assertEquals(Reason.MALFORMED, reason(fraction));
        Map<String, Object> big = claims();
        big.put("exp", 9007199254740992L);
        assertEquals(Reason.MALFORMED, reason(signer.sign(big)), "beyond Number.MAX_SAFE_INTEGER");
    }

    @Test
    void holderTypes() {
        Map<String, Object> c = claims();
        Map<String, Object> holder = new LinkedHashMap<>();
        holder.put("email_masked", null);
        c.put("holder", holder);
        assertEquals(Reason.MALFORMED, reason(signer.sign(c)), "null is not a string");
        c.put("holder", Map.of());
        assertNull(reason(signer.sign(c)));
    }

    @Test
    void neverThrowsForBadInput() {
        assertEquals(Reason.MALFORMED, reason(null));
        assertEquals(Reason.MALFORMED, reason(""));
        assertEquals(Reason.MALFORMED, reason("..."));
        assertEquals(Reason.MALFORMED, reason("a.b.c"));
        assertEquals(Reason.MALFORMED, reason("€.€.€"));
        assertEquals(Reason.MALFORMED, reason("[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[".repeat(1000)));
        String deep = TestSigner.b64("[".repeat(100_000).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertEquals(Reason.MALFORMED, reason(deep + ".e30.e30"));
        String badUtf8 = TestSigner.b64(new byte[] {(byte) 0xC3, 0x28});
        assertEquals(Reason.MALFORMED, reason(badUtf8 + ".e30.e30"));
    }

    @Test
    void isOfflineKey() {
        assertTrue(Verifier.isOfflineKey(" a.b.c\n"));
        assertFalse(Verifier.isOfflineKey("KURKIK-REVIEW-0000"));
        assertFalse(Verifier.isOfflineKey("a.b"));
        assertFalse(Verifier.isOfflineKey("a..c"));
        assertFalse(Verifier.isOfflineKey(null));
    }

    @Test
    void configValidation() {
        assertThrows(IllegalArgumentException.class, () -> VerifierConfig.builder().publicKey("k", "short")
                .environment("x").acceptedProducts("all").build());
        assertThrows(IllegalArgumentException.class, () -> VerifierConfig.builder().publicKey("k", signer.publicKey())
                .environment("x").build(), "no product");
        assertThrows(IllegalArgumentException.class, () -> VerifierConfig.builder().publicKey("k", signer.publicKey())
                .acceptedProducts("all").build(), "no environment");
        assertThrows(IllegalArgumentException.class, () -> VerifierConfig.builder().publicKey("k", signer.publicKey())
                .environment("x").acceptedProducts("all").clockSkew(Duration.ofSeconds(-1)).build());
        assertEquals(Map.of("acme-1", "r-LCvf-hWNV7BhmW70mggWAnFlWEQt-x_6GWUee-Xsc", "b", "c"),
                VerifierConfig.parsePublicKeys(" acme-1:r-LCvf-hWNV7BhmW70mggWAnFlWEQt-x_6GWUee-Xsc , b:c"));
    }

    @Test
    void customClockSkew() {
        Verifier strict = new Verifier(VerifierConfig.builder().publicKey(signer.kid, signer.publicKey())
                .environment("test").acceptedProducts("all").clockSkew(Duration.ZERO).build());
        Map<String, Object> c = claims();
        c.put("iat", NOW + 1);
        assertEquals(Reason.ISSUED_IN_FUTURE,
                ((VerificationResult.Invalid) strict.verify(signer.sign(c), Instant.ofEpochSecond(NOW))).reason());
    }

    @Test
    void reasons() {
        assertEquals(Reason.EXPIRED, Reason.fromCode("expired").orElseThrow());
        assertTrue(Reason.fromCode("nope").isEmpty());
        assertEquals("clock_set_back", Reason.CLOCK_SET_BACK.toString());
        assertFalse(Reason.CLOCK_SET_BACK.fixedByNewLease());
        assertTrue(Reason.EXPIRED.fixedByNewLease());
    }

    @Test
    void holderLineAndEndingSoon() {
        Lease lease = assertInstanceOf(VerificationResult.Valid.class,
                verifier.verify(signer.lease(NOW, 86400 * 10), Instant.ofEpochSecond(NOW))).lease();
        assertEquals("Licensed to Jane D. (j•••@example.com) · Kurkik Review · offline until 2027-01-11",
                HolderLine.format(lease, "Kurkik Review", ZoneOffset.UTC));
        Instant exp = lease.expiresAt();
        assertTrue(lease.endsWithin(exp.minus(Duration.ofDays(3)), Duration.ofDays(3)));
        assertFalse(lease.endsWithin(exp.minus(Duration.ofDays(3)).minusSeconds(1), Duration.ofDays(3)));
        Lease anonymous = new Lease(1, "test", "l", List.of("all"), new Holder(null, null), "manual", 0, 86400, "t",
                Map.of());
        assertEquals("Licensed · P · offline until 1970-01-02", HolderLine.format(anonymous, "P", ZoneOffset.UTC));
    }
}
