package io.github.kurkik.offlinelicenses;

import io.github.kurkik.offlinelicenses.internal.Json;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The deployments this repository runs, built into the SDK: {@code sandbox} and {@code production}. Their server URL,
 * environment, current {@code kid} and public keys are copied from the repository's {@code licensing.config.json} at
 * build time ({@code npm run sdk:deployments}); a new key reaches products through an SDK release. Keys are never
 * fetched at run time.
 *
 * <pre>{@code
 * Deployment sandbox = Deployments.get("sandbox");
 * Verifier verifier = new Verifier(sandbox.verifierConfig("all", "review"));
 * }</pre>
 */
public final class Deployments {
    private static final String RESOURCE = "deployments.json";
    private static volatile Map<String, Deployment> all;

    private Deployments() {
    }

    /**
     * A built-in deployment.
     *
     * @param name {@code sandbox} or {@code production}
     * @return the deployment
     * @throws IllegalArgumentException if there is no deployment with that name
     */
    public static Deployment get(String name) {
        return find(name).orElseThrow(() -> new IllegalArgumentException(
                "no built-in deployment " + name + "; there are " + names()));
    }

    /**
     * A built-in deployment, if it exists.
     *
     * @param name the deployment's name
     * @return the deployment, or empty
     */
    public static Optional<Deployment> find(String name) {
        return Optional.ofNullable(load().get(name));
    }

    /**
     * The names of the built-in deployments.
     *
     * @return the names, in file order
     */
    public static Set<String> names() {
        return load().keySet();
    }

    private static Map<String, Deployment> load() {
        Map<String, Deployment> loaded = all;
        if (loaded == null) {
            try (InputStream in = Deployments.class.getResourceAsStream(RESOURCE)) {
                if (in == null) {
                    throw new IllegalStateException(RESOURCE + " is missing from the SDK");
                }
                loaded = parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            all = loaded;
        }
        return loaded;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Deployment> parse(String json) {
        Map<String, Object> root = Json.parseObject(json);
        if (root == null || !Long.valueOf(1).equals(root.get("format")) || !(root.get("deployments") instanceof Map)) {
            throw new IllegalStateException(RESOURCE + " is not format 1");
        }
        Map<String, Deployment> out = new LinkedHashMap<>();
        ((Map<String, Object>) root.get("deployments")).forEach((name, value) -> {
            Map<String, Object> d = (Map<String, Object>) value;
            Object url = d.get("server_url");
            Map<String, String> keys = new LinkedHashMap<>();
            ((Map<String, Object>) d.get("public_keys")).forEach((kid, key) -> keys.put(kid, (String) key));
            out.put(name, new Deployment(url instanceof String ? URI.create((String) url) : null,
                    (String) d.get("env"), (String) d.get("kid"), keys));
        });
        return Collections.unmodifiableMap(out);
    }
}
