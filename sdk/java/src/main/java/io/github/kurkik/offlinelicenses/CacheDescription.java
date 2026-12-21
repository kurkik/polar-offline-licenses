package io.github.kurkik.offlinelicenses;

import java.nio.file.Path;

/**
 * What the cache holds for one license key, for {@code licence status} ({@link Licensing#describe}).
 *
 * @param file the lease file, whether or not it exists
 * @param entry the file's content, or {@code null} if there is no valid file
 * @param check the cached lease checked now, or {@code null} if there is no lease
 */
public record CacheDescription(Path file, CacheEntry entry, VerificationResult check) {
}
