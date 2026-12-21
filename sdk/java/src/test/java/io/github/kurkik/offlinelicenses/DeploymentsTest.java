package io.github.kurkik.offlinelicenses;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kurkik.offlinelicenses.internal.Json;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Built-in deployments: the bundled copy matches sdk/deployments.json (generated from licensing.config.json). */
class DeploymentsTest {

    @Test
    @SuppressWarnings("unchecked")
    void matchesTheSharedFile() throws Exception {
        Map<String, Object> shared = (Map<String, Object>) Json.parse(
                Files.readString(Paths.get("..", "deployments.json"), StandardCharsets.UTF_8));
        Map<String, Object> deployments = (Map<String, Object>) shared.get("deployments");
        assertEquals(deployments.keySet(), Deployments.names());
        deployments.forEach((name, value) -> {
            Map<String, Object> d = (Map<String, Object>) value;
            Deployment built = Deployments.get(name);
            assertEquals(d.get("server_url") == null ? null : URI.create((String) d.get("server_url")), built.serverUrl());
            assertEquals(d.get("env"), built.env());
            assertEquals(d.get("kid"), built.kid());
            assertEquals(d.get("public_keys"), built.publicKeys());
        });
    }

    @Test
    void sandboxSignsWithAKeyItPublishes() {
        Deployment sandbox = Deployments.get("sandbox");
        assertEquals("sandbox", sandbox.env());
        assertTrue(sandbox.publicKeys().containsKey(sandbox.kid()));
        assertTrue(sandbox.serverUrl().isAbsolute());
        new Verifier(sandbox.verifierConfig("all"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void aDeploymentWithoutKeysRejectsEverything() {
        Deployment none = new Deployment(URI.create("https://license.example.com"), "production", "p-1", Map.of());
        Verifier verifier = new Verifier(none.verifierConfig("all"));
        List<Map<String, Object>> cases = (List<Map<String, Object>>) VectorsTest.VECTORS.get("verify");
        for (Map<String, Object> c : cases) {
            VerificationResult r = verifier.verify((String) c.get("token"), Instant.ofEpochSecond((Long) c.get("now")));
            Reason reason = assertInstanceOf(VerificationResult.Invalid.class, r).reason();
            assertTrue(reason.ordinal() <= Reason.UNKNOWN_KEY.ordinal(), c.get("name") + ": " + reason);
        }
        Deployment production = Deployments.get("production");
        String valid = (String) cases.get(0).get("token");
        assertEquals(Reason.UNKNOWN_KEY, ((VerificationResult.Invalid) new Verifier(production.verifierConfig("all"))
                .verify(valid, Instant.ofEpochSecond(1798761600L))).reason());
    }

    @Test
    void licensingConfigFromADeployment() {
        LicensingConfig c = LicensingConfig.builder().deployment(Deployments.get("sandbox"), "all", "review")
                .namespace("review").cacheDirectory(Paths.get("cache")).build();
        assertEquals(Deployments.get("sandbox").serverUrl(), c.serverUrl());
        assertEquals("sandbox", c.verifier().environment());
        assertEquals(Duration.ofMinutes(5), c.verifier().clockSkew());
        assertThrows(IllegalArgumentException.class, () -> LicensingConfig.builder()
                .deployment(new Deployment(null, "x", "k", Map.of()), "all"));
    }

    @Test
    void unknownName() {
        assertThrows(IllegalArgumentException.class, () -> Deployments.get("staging"));
        assertTrue(Deployments.find("staging").isEmpty());
    }

    @Test
    void rejectsAnotherFormat() {
        assertThrows(IllegalStateException.class, () -> Deployments.parse("{\"format\":2,\"deployments\":{}}"));
    }
}
