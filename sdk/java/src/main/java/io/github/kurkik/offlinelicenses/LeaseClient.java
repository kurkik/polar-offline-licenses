package io.github.kurkik.offlinelicenses;

import io.github.kurkik.offlinelicenses.internal.Json;
import io.github.kurkik.offlinelicenses.internal.Text;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Asks a polar-offline-licenses server for leases ({@code POST /v1/lease}) and reads its settings
 * ({@code GET /v1/info}). No disk, no caching; thread-safe.
 *
 * <pre>{@code
 * LeaseClient client = new LeaseClient(URI.create("https://license-sandbox.pavelon.dev"));
 * LeaseResponse answer = client.requestLease(licenseKey, false);
 * }</pre>
 */
public final class LeaseClient {
    /** The {@code User-Agent} the default transport sends. */
    public static final String USER_AGENT = "polar-offline-licenses-java/1.0";

    /** The default timeout of a request: 30 seconds. */
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(30);

    private final URI serverUrl;
    private final HttpTransport transport;
    private final Duration timeout;

    /**
     * A client with the {@link HttpTransport#jdk() default transport} and {@link #DEFAULT_TIMEOUT}.
     *
     * @param serverUrl the server, such as {@code https://license.example.com}; a path is kept as a prefix
     */
    public LeaseClient(URI serverUrl) {
        this(serverUrl, HttpTransport.jdk(), DEFAULT_TIMEOUT);
    }

    /**
     * A client with your transport and timeout.
     *
     * @param serverUrl the server
     * @param transport sends the requests
     * @param timeout the default timeout of a request
     */
    public LeaseClient(URI serverUrl, HttpTransport transport, Duration timeout) {
        this.serverUrl = Objects.requireNonNull(serverUrl, "serverUrl");
        this.transport = Objects.requireNonNull(transport, "transport");
        this.timeout = Objects.requireNonNull(timeout, "timeout");
        if (!serverUrl.isAbsolute()) {
            throw new IllegalArgumentException("serverUrl must be absolute: " + serverUrl);
        }
    }

    /**
     * The server this client talks to.
     *
     * @return the server URL
     */
    public URI serverUrl() {
        return serverUrl;
    }

    private URI endpoint(String path) {
        String base = serverUrl.toString();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return URI.create(base + path);
    }

    /**
     * Asks for a lease with the default timeout. Never throws for network or server problems.
     *
     * @param licenseKey the Polar license key; surrounding whitespace is removed
     * @param offline true for an offline key (may last longer; only for the server's offline products)
     * @return the answer
     */
    public LeaseResponse requestLease(String licenseKey, boolean offline) {
        return requestLease(licenseKey, offline, timeout);
    }

    /**
     * Asks for a lease. Never throws for network or server problems.
     *
     * @param licenseKey the Polar license key; surrounding whitespace is removed
     * @param offline true for an offline key
     * @param timeout how long to wait for the answer
     * @return the answer
     */
    public LeaseResponse requestLease(String licenseKey, boolean offline, Duration timeout) {
        Objects.requireNonNull(licenseKey, "licenseKey");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("key", Text.trim(licenseKey));
        body.put("offline", offline);
        HttpTransport.Response response;
        try {
            response = transport.send(new HttpTransport.Request("POST", endpoint("/v1/lease"), Json.write(body), timeout));
        } catch (HttpTimeoutException e) {
            return new LeaseResponse.Unavailable(0, "timeout");
        } catch (IOException | RuntimeException e) {
            return new LeaseResponse.Unavailable(0, e.getClass().getSimpleName()
                    + (e.getMessage() == null ? "" : ": " + e.getMessage()));
        }
        Map<String, Object> json = Json.parseObject(response.body());
        String error = json != null && json.get("error") instanceof String ? (String) json.get("error") : null;
        switch (response.status()) {
            case 200: {
                Object lease = json == null ? null : json.get("lease");
                if (!(lease instanceof String) || ((String) lease).isEmpty()) {
                    return new LeaseResponse.Unavailable(200, "200 without a lease");
                }
                Object expiresAt = json.get("expires_at");
                return new LeaseResponse.Issued((String) lease, expiresAt instanceof String ? (String) expiresAt : null);
            }
            case 403:
                return new LeaseResponse.NoAccess(error != null ? error : "no_access");
            case 400:
                return new LeaseResponse.Rejected(error);
            default:
                return new LeaseResponse.Unavailable(response.status(), error != null ? error : "HTTP " + response.status());
        }
    }

    /**
     * Reads the server's public settings with the default timeout.
     *
     * @return the settings
     * @throws IOException if there is no answer, the status isn't 200, or the body isn't the expected JSON
     */
    @SuppressWarnings("unchecked")
    public Info info() throws IOException {
        HttpTransport.Response response = transport.send(new HttpTransport.Request("GET", endpoint("/v1/info"), null, timeout));
        if (response.status() != 200) {
            throw new IOException("GET /v1/info answered " + response.status());
        }
        Map<String, Object> json = Json.parseObject(response.body());
        if (json == null) {
            throw new IOException("GET /v1/info did not answer a JSON object");
        }
        List<String> prefixes = new ArrayList<>();
        if (json.get("offline_prefixes") instanceof List) {
            for (Object p : (List<Object>) json.get("offline_prefixes")) {
                if (p instanceof String) {
                    prefixes.add((String) p);
                }
            }
        }
        Map<String, String> names = new LinkedHashMap<>();
        if (json.get("products") instanceof Map) {
            ((Map<String, Object>) json.get("products")).forEach((code, p) -> {
                if (p instanceof Map && ((Map<String, Object>) p).get("name") instanceof String) {
                    names.put(code, (String) ((Map<String, Object>) p).get("name"));
                }
            });
        }
        return new Info(stringOrNull(json.get("env")), stringOrNull(json.get("portal_url")), prefixes, names,
                (Map<String, Object>) Json.freeze(json));
    }

    private static String stringOrNull(Object o) {
        return o instanceof String ? (String) o : null;
    }

    @Override
    public String toString() {
        return "LeaseClient[" + serverUrl + "]";
    }
}
