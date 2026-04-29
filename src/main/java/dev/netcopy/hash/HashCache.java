package dev.netcopy.hash;

import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory cache of file content hashes keyed by absolute path. A cached entry is considered
 * valid only when the caller's {@code (size, mtime)} match the cached values — any difference
 * is treated as a miss (and the stale entry remains until it is overwritten or invalidated).
 *
 * <p>Thread-safe. No persistence: the cache is rebuilt per process. Stored hashes are 16-byte
 * XXH3-128 values; they are defensively copied on {@link #put} and {@link #get} so callers
 * cannot mutate them via the cache.
 */
public final class HashCache {

    private final ConcurrentHashMap<Path, Entry> map = new ConcurrentHashMap<>();

    /**
     * @return cached hash if {@code (size, mtime)} match; {@code null} otherwise.
     */
    public byte[] get(Path absPath, long size, long mtime) {
        Objects.requireNonNull(absPath, "absPath");
        Entry e = map.get(absPath);
        if (e == null) return null;
        if (e.size != size || e.mtime != mtime) return null;
        return e.hash.clone();
    }

    /**
     * Stores the hash for {@code absPath}. Any prior entry is replaced.
     *
     * @param hash 16-byte XXH3-128 digest; defensively copied.
     */
    public void put(Path absPath, long size, long mtime, byte[] hash) {
        Objects.requireNonNull(absPath, "absPath");
        Objects.requireNonNull(hash, "hash");
        map.put(absPath, new Entry(size, mtime, hash.clone()));
    }

    /**
     * Removes the entry for {@code absPath}, if any.
     */
    public void invalidate(Path absPath) {
        Objects.requireNonNull(absPath, "absPath");
        map.remove(absPath);
    }

    private record Entry(long size, long mtime, byte[] hash) {}
}
