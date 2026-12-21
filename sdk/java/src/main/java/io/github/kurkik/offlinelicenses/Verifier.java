package io.github.kurkik.offlinelicenses;

import io.github.kurkik.offlinelicenses.internal.Json;
import io.github.kurkik.offlinelicenses.internal.Text;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Checks offline keys and leases, with no network and no disk ({@code docs/validating.md}, "The check").
 *
 * <p>Thread-safe; build one per configuration and reuse it.
 *
 * <pre>{@code
 * Verifier verifier = new Verifier(config);
 * VerificationResult result = verifier.verify(token, Instant.now(), lastSeen);
 * if (result instanceof VerificationResult.Valid valid) {
 *     System.err.println("Licensed to " + valid.lease().holderText());
 * } else if (result instanceof VerificationResult.Invalid invalid) {
 *     System.err.println("Offline key refused: " + invalid.reason());
 * }
 * }</pre>
 */
public final class Verifier {
    /** X.509 SubjectPublicKeyInfo prefix of a raw Ed25519 public key (RFC 8410). */
    private static final byte[] ED25519_SPKI_PREFIX = {
        0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00
    };

    private final VerifierConfig config;
    private final Map<String, PublicKey> keys;

    /**
     * Creates a verifier.
     *
     * @param config what the check accepts
     * @throws IllegalArgumentException if a public key isn't a valid Ed25519 key
     */
    public Verifier(VerifierConfig config) {
        this.config = Objects.requireNonNull(config, "config");
        Map<String, PublicKey> decoded = new HashMap<>();
        config.publicKeys().forEach((kid, raw) -> decoded.put(kid, ed25519(kid, Text.base64Url(raw))));
        this.keys = Map.copyOf(decoded);
    }

    private static PublicKey ed25519(String kid, byte[] raw) {
        byte[] spki = new byte[ED25519_SPKI_PREFIX.length + raw.length];
        System.arraycopy(ED25519_SPKI_PREFIX, 0, spki, 0, ED25519_SPKI_PREFIX.length);
        System.arraycopy(raw, 0, spki, ED25519_SPKI_PREFIX.length, raw.length);
        try {
            return KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(spki));
        } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException("public key " + kid + " is not a valid Ed25519 key", e);
        }
    }

    /**
     * The settings this verifier checks against.
     *
     * @return the settings
     */
    public VerifierConfig config() {
        return config;
    }

    /**
     * Checks a token with no clock-rollback record.
     *
     * @param token an offline key or lease (compact JWS); surrounding whitespace is ignored; {@code null} is malformed
     * @param now the current time
     * @return the result; never throws for bad input
     */
    public VerificationResult verify(String token, Instant now) {
        return verify(token, now, null);
    }

    /**
     * Runs the check. The first step that fails gives the {@link Reason}.
     *
     * @param token an offline key or lease (compact JWS); surrounding whitespace is ignored; {@code null} is malformed
     * @param now the current time
     * @param lastSeen the latest time a check passed (kept by {@code LastSeen}), or {@code null} if none was recorded
     * @return the result; never throws for bad input
     */
    public VerificationResult verify(String token, Instant now, Instant lastSeen) {
        Objects.requireNonNull(now, "now");
        if (token == null) {
            return new VerificationResult.Invalid(Reason.MALFORMED);
        }
        String trimmed = Text.trim(token);

        // B: three non-empty base64url parts, header a JSON object with alg EdDSA.
        String[] parts = trimmed.split("\\.", -1);
        if (parts.length != 3) {
            return new VerificationResult.Invalid(Reason.MALFORMED);
        }
        for (String part : parts) {
            if (!Text.isBase64Url(part)) {
                return new VerificationResult.Invalid(Reason.MALFORMED);
            }
        }
        Map<String, Object> header = jsonObject(Text.base64Url(parts[0]));
        if (header == null) {
            return new VerificationResult.Invalid(Reason.MALFORMED);
        }
        if (!"EdDSA".equals(header.get("alg"))) {
            return new VerificationResult.Invalid(Reason.UNSUPPORTED_ALGORITHM);
        }

        // C: a trusted kid.
        Object kid = header.get("kid");
        PublicKey key = kid instanceof String ? keys.get(kid) : null;
        if (key == null) {
            return new VerificationResult.Invalid(Reason.UNKNOWN_KEY);
        }

        // D: the signature over "<header>.<payload>".
        byte[] signature = Text.base64Url(parts[2]);
        if (signature.length != 64 || !signatureValid(key, parts[0] + "." + parts[1], signature)) {
            return new VerificationResult.Invalid(Reason.BAD_SIGNATURE);
        }

        // After D: the payload must be a JSON object; v before the other claims' types.
        Map<String, Object> claims = jsonObject(Text.base64Url(parts[1]));
        if (claims == null) {
            return new VerificationResult.Invalid(Reason.MALFORMED);
        }
        Long v = Json.safeInteger(claims.get("v"));
        if (v == null || v != 1) {
            return new VerificationResult.Invalid(Reason.UNSUPPORTED_VERSION);
        }
        Lease lease = lease(claims, trimmed);
        if (lease == null) {
            return new VerificationResult.Invalid(Reason.MALFORMED);
        }

        // E: environment.
        if (!lease.env().equals(config.environment())) {
            return new VerificationResult.Invalid(Reason.WRONG_ENVIRONMENT, lease);
        }
        // F: at least one accepted product.
        if (lease.products().stream().noneMatch(config.acceptedProducts()::contains)) {
            return new VerificationResult.Invalid(Reason.NO_ACCEPTED_PRODUCT, lease);
        }
        long nowS = now.getEpochSecond();
        long skew = config.clockSkew().getSeconds();
        // G: not issued in the future.
        if (lease.iat() > nowS + skew) {
            return new VerificationResult.Invalid(Reason.ISSUED_IN_FUTURE, lease);
        }
        // H: the clock was not set back.
        if (lastSeen != null && nowS < lastSeen.getEpochSecond() - skew) {
            return new VerificationResult.Invalid(Reason.CLOCK_SET_BACK, lease);
        }
        // I: not expired.
        if (nowS >= lease.exp()) {
            return new VerificationResult.Invalid(Reason.EXPIRED, lease);
        }
        return new VerificationResult.Valid(lease);
    }

    /**
     * Whether a value has the shape of an offline key: three non-empty base64url parts separated by dots, after
     * trimming. Anything else is treated as a license key ({@code docs/validating.md}, "Where keys come from").
     *
     * @param value a key or token
     * @return true if it looks like an offline key
     */
    public static boolean isOfflineKey(String value) {
        if (value == null) {
            return false;
        }
        String[] parts = Text.trim(value).split("\\.", -1);
        if (parts.length != 3) {
            return false;
        }
        for (String part : parts) {
            if (!Text.isBase64Url(part)) {
                return false;
            }
        }
        return true;
    }

    private static boolean signatureValid(PublicKey key, String signed, byte[] signature) {
        try {
            Signature verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(key);
            verifier.update(signed.getBytes(StandardCharsets.US_ASCII));
            return verifier.verify(signature);
        } catch (GeneralSecurityException | RuntimeException e) {
            return false;
        }
    }

    private static Map<String, Object> jsonObject(byte[] bytes) {
        String text = Text.utf8(bytes);
        return text == null ? null : Json.parseObject(text);
    }

    @SuppressWarnings("unchecked")
    private static Lease lease(Map<String, Object> claims, String token) {
        if (!(claims.get("env") instanceof String)
                || !(claims.get("lic") instanceof String)
                || !(claims.get("basis") instanceof String)
                || !(claims.get("products") instanceof List)
                || !(claims.get("holder") instanceof Map)) {
            return null;
        }
        List<String> products = new ArrayList<>();
        for (Object p : (List<Object>) claims.get("products")) {
            if (!(p instanceof String)) {
                return null;
            }
            products.add((String) p);
        }
        Map<String, Object> h = (Map<String, Object>) claims.get("holder");
        Object name = h.get("name");
        Object email = h.get("email_masked");
        if ((h.containsKey("name") && !(name instanceof String))
                || (h.containsKey("email_masked") && !(email instanceof String))) {
            return null;
        }
        Long iat = Json.safeInteger(claims.get("iat"));
        Long exp = Json.safeInteger(claims.get("exp"));
        if (iat == null || exp == null) {
            return null;
        }
        return new Lease(1, (String) claims.get("env"), (String) claims.get("lic"), products,
                new Holder((String) name, (String) email), (String) claims.get("basis"), iat, exp, token,
                (Map<String, Object>) Json.freeze(claims));
    }

    @Override
    public String toString() {
        return "Verifier[env=" + config.environment() + ", kids=" + config.publicKeys().keySet()
                + ", accepted=" + config.acceptedProducts() + "]";
    }
}
