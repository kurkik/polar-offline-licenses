package io.github.kurkik.offlinelicenses;

import java.util.ArrayList;
import java.util.List;

/** A {@link KeyStore} in memory, for tests and for products that get their key some other way. Thread-safe. */
public final class InMemoryKeyStore implements KeyStore {
    private final boolean single;
    private final List<String> keys = new ArrayList<>();

    /**
     * A store holding several keys.
     *
     * @param keys initial keys
     */
    public InMemoryKeyStore(String... keys) {
        this(false);
        for (String k : keys) {
            save(k);
        }
    }

    private InMemoryKeyStore(boolean single) {
        this.single = single;
    }

    /**
     * A store holding at most one key: {@link #save} replaces it.
     *
     * @return the store
     */
    public static InMemoryKeyStore single() {
        return new InMemoryKeyStore(true);
    }

    @Override
    public synchronized List<String> keys() {
        return List.copyOf(keys);
    }

    @Override
    public synchronized void save(String key) {
        if (single) {
            keys.clear();
        }
        if (!keys.contains(key)) {
            keys.add(key);
        }
    }

    @Override
    public synchronized void delete(String key) {
        keys.remove(key);
    }

    @Override
    public synchronized String toString() {
        return "InMemoryKeyStore[" + keys.size() + " keys]";
    }
}
