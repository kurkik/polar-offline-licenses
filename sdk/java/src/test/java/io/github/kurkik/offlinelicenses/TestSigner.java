package io.github.kurkik.offlinelicenses;

import io.github.kurkik.offlinelicenses.internal.Json;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Signs test leases with a key generated for the test run. */
final class TestSigner {
    static final String ENV = "test";

    final String kid;
    final KeyPair keys;

    TestSigner(String kid) {
        this.kid = kid;
        try {
            this.keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The raw 32-byte public key, base64url: the last 32 bytes of the X.509 encoding. */
    String publicKey() {
        byte[] spki = keys.getPublic().getEncoded();
        return b64(Arrays.copyOfRange(spki, spki.length - 32, spki.length));
    }

    VerifierConfig config(String... accepted) {
        return VerifierConfig.builder().publicKey(kid, publicKey()).environment(ENV)
                .acceptedProducts(accepted.length == 0 ? new String[] {"all", "review"} : accepted).build();
    }

    static String b64(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static Map<String, Object> header(String kid) {
        Map<String, Object> h = new LinkedHashMap<>();
        h.put("alg", "EdDSA");
        h.put("typ", "offline-lease+jwt");
        h.put("kid", kid);
        return h;
    }

    /** Claims of a regular lease for product {@code all}, issued at {@code iat}, valid for {@code ttl} seconds. */
    static Map<String, Object> claims(long iat, long ttl) {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("v", 1L);
        c.put("env", ENV);
        c.put("lic", "00000000-0000-4000-8000-000000000001");
        c.put("products", List.of("all"));
        Map<String, Object> holder = new LinkedHashMap<>();
        holder.put("name", "Jane D.");
        holder.put("email_masked", "j•••@example.com");
        c.put("holder", holder);
        c.put("basis", "renewing");
        c.put("iat", iat);
        c.put("exp", iat + ttl);
        return c;
    }

    String sign(Map<String, Object> header, Map<String, Object> claims) {
        return signRaw(Json.write(header), Json.write(claims));
    }

    String sign(Map<String, Object> claims) {
        return sign(header(kid), claims);
    }

    String lease(long iat, long ttl) {
        return sign(claims(iat, ttl));
    }

    String signRaw(String headerJson, String payloadJson) {
        String signed = b64(headerJson.getBytes(StandardCharsets.UTF_8)) + "."
                + b64(payloadJson.getBytes(StandardCharsets.UTF_8));
        try {
            Signature s = Signature.getInstance("Ed25519");
            s.initSign(keys.getPrivate());
            s.update(signed.getBytes(StandardCharsets.US_ASCII));
            return signed + "." + b64(s.sign());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
