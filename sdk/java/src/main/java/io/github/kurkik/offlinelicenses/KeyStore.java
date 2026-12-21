package io.github.kurkik.offlinelicenses;

import java.io.IOException;
import java.util.List;

/**
 * Where a product keeps the keys a user gave it ({@code licence set}): source 4 of {@code docs/validating.md}, "Where
 * keys come from". A key may be a license key or an offline key. Implement it on your OS keychain or password safe;
 * the SDK includes {@link InMemoryKeyStore} and {@link FileKeyStore}.
 */
public interface KeyStore {

    /**
     * The stored keys, in the order they should be tried.
     *
     * @return the keys, possibly empty
     * @throws IOException if the store can't be read
     */
    List<String> keys() throws IOException;

    /**
     * Stores a key. A store that holds one key replaces it; one that holds several adds it if absent.
     *
     * @param key a trimmed license key or offline key
     * @throws IOException if the store can't be written
     */
    void save(String key) throws IOException;

    /**
     * Removes a key, if stored.
     *
     * @param key a trimmed key
     * @throws IOException if the store can't be written
     */
    void delete(String key) throws IOException;
}
