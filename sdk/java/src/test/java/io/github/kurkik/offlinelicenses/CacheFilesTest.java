package io.github.kurkik.offlinelicenses;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kurkik.offlinelicenses.internal.Json;
import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Lease files, the last-seen file and the key stores (docs/validating.md, Caching → Files). */
class CacheFilesTest {
    @TempDir
    Path dir;

    static final String KEY = "ACME-REVIEW-1";

    @Test
    void writesTheDocumentedFormat() throws Exception {
        LeaseCache cache = new LeaseCache(dir.resolve("sub"), "review");
        cache.write(KEY, new CacheEntry("a.b.c", 1798675200L, LastResult.ISSUED));
        Path file = cache.file(KEY);
        assertEquals("lease-review-" + LeaseCache.keyHash(KEY) + ".json", file.getFileName().toString());
        assertEquals(Map.of("format", 1L, "lease", "a.b.c", "renewal_attempted_at", 1798675200L, "last_result", "issued"),
                Json.parse(Files.readString(file)));
        cache.write(KEY, new CacheEntry(null, 5, LastResult.NO_ACCESS));
        assertEquals(Map.of("format", 1L, "renewal_attempted_at", 5L, "last_result", "no_access"),
                Json.parse(Files.readString(file)), "lease absent after a 403");
    }

    @Test
    void ownerOnlyAndNoTemporaryFilesLeft() throws IOException {
        if (!FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
            return;
        }
        LeaseCache cache = new LeaseCache(dir.resolve("new"), "review");
        cache.write(KEY, CacheEntry.EMPTY);
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(cache.file(KEY))));
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.resolve("new"))));
        try (var files = Files.list(dir.resolve("new"))) {
            assertEquals(List.of(cache.file(KEY)), files.toList());
        }
        new LastSeen(dir, "review").record(Instant.ofEpochSecond(10));
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.resolve("last-seen-review"))));
    }

    @Test
    void keyIsTrimmedBeforeHashing() {
        assertEquals(LeaseCache.keyHash(KEY), LeaseCache.keyHash("\t" + KEY + " \n"));
        assertEquals(new LeaseCache(dir, "x").file(KEY), new LeaseCache(dir, "x").file(" " + KEY));
    }

    @Test
    void unknownFieldsIgnoredAndDroppedOnWrite() throws IOException {
        LeaseCache cache = new LeaseCache(dir, "review");
        Files.writeString(cache.file(KEY),
                "{\"format\":1,\"lease\":\"a.b.c\",\"renewal_attempted_at\":7,\"last_result\":\"rejected\",\"x\":[1]}");
        CacheEntry entry = cache.read(KEY).orElseThrow();
        assertEquals(new CacheEntry("a.b.c", 7, LastResult.REJECTED), entry);
        cache.write(KEY, entry);
        assertFalse(Files.readString(cache.file(KEY)).contains("\"x\""));
    }

    @Test
    void invalidFilesAreAbsent() throws IOException {
        LeaseCache cache = new LeaseCache(dir, "review");
        assertEquals(Optional.empty(), cache.read(KEY));
        for (String bad : new String[] {"", "not json", "[]", "{\"format\":2,\"lease\":\"a.b.c\"}", "{\"lease\":\"a.b.c\"}"}) {
            Files.writeString(cache.file(KEY), bad);
            assertEquals(Optional.empty(), cache.read(KEY), bad);
        }
        Files.writeString(cache.file(KEY), "{\"format\":1,\"lease\":5,\"renewal_attempted_at\":\"x\",\"last_result\":\"?\"}");
        assertEquals(Optional.of(CacheEntry.EMPTY), cache.read(KEY), "wrong types read as absent fields");
    }

    @Test
    void delete() throws IOException {
        LeaseCache cache = new LeaseCache(dir, "review");
        assertFalse(cache.delete(KEY));
        cache.write(KEY, CacheEntry.EMPTY);
        assertTrue(cache.delete(KEY));
        assertFalse(Files.exists(cache.file(KEY)));
    }

    @Test
    void namespacesKeepApart() throws IOException {
        new LeaseCache(dir, "cli").write(KEY, new CacheEntry("a.b.c", 1, LastResult.ISSUED));
        assertEquals(Optional.empty(), new LeaseCache(dir, "review").read(KEY));
        assertThrows(IllegalArgumentException.class, () -> new LeaseCache(dir, "a/b"));
        assertThrows(IllegalArgumentException.class, () -> new LeaseCache(dir, ""));
    }

    @Test
    void defaultDirectory() {
        Path home = Paths.get("/home/u");
        Map<String, String> env = new java.util.HashMap<>();
        assertEquals(Paths.get("/home/u/Library/Application Support/kurkik"),
                LeaseCache.defaultDirectory("kurkik", "KURKIK_CACHE", env::get, "Mac OS X", home));
        assertEquals(Paths.get("/home/u/.local/state/kurkik"),
                LeaseCache.defaultDirectory("kurkik", "KURKIK_CACHE", env::get, "Linux", home));
        env.put("XDG_STATE_HOME", "/xdg");
        assertEquals(Paths.get("/xdg/kurkik"), LeaseCache.defaultDirectory("kurkik", null, env::get, "Linux", home));
        env.put("XDG_STATE_HOME", "relative");
        assertEquals(Paths.get("/home/u/.local/state/kurkik"),
                LeaseCache.defaultDirectory("kurkik", null, env::get, "Linux", home), "relative XDG paths are ignored");
        env.put("LOCALAPPDATA", "/appdata");
        assertEquals(Paths.get("/appdata/kurkik"), LeaseCache.defaultDirectory("kurkik", null, env::get, "Windows 11", home));
        env.put("KURKIK_CACHE", " /ci/cache ");
        assertEquals(Paths.get("/ci/cache"), LeaseCache.defaultDirectory("kurkik", "KURKIK_CACHE", env::get, "Linux", home));
        assertTrue(LeaseCache.defaultDirectory("kurkik", "POL_UNSET_VARIABLE_X").endsWith("kurkik"));
    }

    @Test
    void lastSeenKeepsTheMaximumAndWritesHourly() throws IOException {
        LastSeen lastSeen = new LastSeen(dir, "review");
        assertEquals(Optional.empty(), lastSeen.read());
        assertTrue(lastSeen.record(Instant.ofEpochSecond(10_000)));
        assertEquals("10000\n", Files.readString(lastSeen.file()));
        assertFalse(lastSeen.record(Instant.ofEpochSecond(10_000 + 3599)));
        assertFalse(lastSeen.record(Instant.ofEpochSecond(5_000)), "an earlier time never lowers the record");
        assertTrue(lastSeen.record(Instant.ofEpochSecond(10_000 + 3600)));
        assertEquals(Instant.ofEpochSecond(13_600), lastSeen.read().orElseThrow());
        Files.writeString(lastSeen.file(), "garbage");
        assertEquals(Optional.empty(), lastSeen.read());
        assertTrue(lastSeen.record(Instant.ofEpochSecond(1)));
        assertTrue(lastSeen.delete());
        assertEquals(Optional.empty(), lastSeen.read());
    }

    @Test
    void fileKeyStore() throws IOException {
        FileKeyStore store = new FileKeyStore(dir.resolve("keys"));
        assertEquals(List.of(), store.keys());
        store.save(" A-1 ");
        store.save("B-2");
        store.save("A-1");
        assertEquals(List.of("A-1", "B-2"), store.keys());
        assertEquals(List.of("A-1", "B-2"), new FileKeyStore(dir.resolve("keys")).keys());
        store.delete("A-1");
        assertEquals(List.of("B-2"), store.keys());
        assertThrows(IllegalArgumentException.class, () -> store.save("a\nb"));
        assertThrows(IllegalArgumentException.class, () -> store.save(" "));

        FileKeyStore single = FileKeyStore.single(dir.resolve("one"));
        single.save("A-1");
        single.save("B-2");
        assertEquals(List.of("B-2"), single.keys());
    }

    @Test
    void inMemoryKeyStore() {
        InMemoryKeyStore store = new InMemoryKeyStore("A-1", "B-2", "A-1");
        assertEquals(List.of("A-1", "B-2"), store.keys());
        store.delete("A-1");
        assertEquals(List.of("B-2"), store.keys());
        InMemoryKeyStore single = InMemoryKeyStore.single();
        single.save("A-1");
        single.save("B-2");
        assertEquals(List.of("B-2"), single.keys());
    }

    @Test
    void lastResultCodes() {
        assertEquals(LastResult.NO_ACCESS, LastResult.of(new LeaseResponse.NoAccess("no_access")));
        assertEquals(LastResult.REJECTED, LastResult.of(new LeaseResponse.Rejected(null)));
        assertEquals(LastResult.UNAVAILABLE, LastResult.of(new LeaseResponse.Unavailable(0, "timeout")));
        assertEquals(LastResult.ISSUED, LastResult.of(new LeaseResponse.Issued("a.b.c", null)));
        assertEquals(Optional.of(LastResult.UNAVAILABLE), LastResult.fromCode("unavailable"));
        assertEquals("issued", LastResult.ISSUED.toString());
    }
}
