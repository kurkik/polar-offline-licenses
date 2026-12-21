package io.github.kurkik.offlinelicenses;

import java.util.List;
import java.util.Map;

/**
 * The server's public settings from {@code GET /v1/info}.
 *
 * @param env the deployment's environment, or {@code null}
 * @param portalUrl the Polar customer portal, where customers find their license keys, or {@code null}
 * @param offlinePrefixes license key prefixes that get offline keys
 * @param productNames product code to display name
 * @param json the whole answer as parsed JSON, for fields not modelled here (such as {@code page})
 */
public record Info(
        String env, String portalUrl, List<String> offlinePrefixes, Map<String, String> productNames,
        Map<String, Object> json) {

    /**
     * Copies the lists and maps.
     *
     * @param env the environment
     * @param portalUrl the portal URL
     * @param offlinePrefixes the prefixes
     * @param productNames the product names
     * @param json the whole answer
     */
    public Info {
        offlinePrefixes = List.copyOf(offlinePrefixes);
        productNames = Map.copyOf(productNames);
        json = java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(json));
    }
}
