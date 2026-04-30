package dev.netcopy.server;

import dev.netcopy.transfer.Manifest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.Iterator;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * In-memory registry of recently-planned manifests. Each entry has a fixed TTL after which
 * {@link #evictExpired()} removes it; callers either invoke eviction directly (typically in
 * tests) or rely on a background cleaner started by {@link #startBackgroundCleanup}.
 *
 * <p>Manifests are keyed by their {@link Manifest#manifestId()} {@link UUID}. The registry
 * does not persist anything to disk — restarting the process clears all stored manifests.
 *
 * <p>Thread-safe. The backing map is a {@link ConcurrentHashMap}; eviction is a single,
 * non-blocking sweep over the entry set that uses {@link Iterator#remove()} for safety
 * against concurrent mutations.
 */
public final class ManifestRegistry implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(ManifestRegistry.class);

    /** Default time-to-live for manifests stored without an explicit TTL: 24 hours. */
    public static final Duration DEFAULT_TTL = Duration.ofHours(24);

    /**
     * Hard cap on the number of stored manifests, INCLUDING expired-but-not-yet-evicted ones.
     * Even with the background cleanup running every 15 min, a burst of plan requests could
     * accumulate enough entries to OOM the JVM if no upper bound were enforced. At 10k entries
     * × ~5 KiB each (a typical manifest with ~25 file entries), the registry caps at ~50 MiB
     * worst case — comfortable on any sensible host. When full, the OLDEST entry is evicted
     * to make room (LRU-by-storedAt rather than reject — manifests are commonly produced in
     * bursts and a small batch of brand-new entries is more useful than a sticky old one).
     */
    public static final int MAX_ENTRIES = 10_000;

    private final ConcurrentHashMap<UUID, Entry> entries = new ConcurrentHashMap<>();
    private final Duration ttl;
    private final TimeSource clock;

    private final AtomicBoolean closed = new AtomicBoolean(false);
    private volatile ScheduledExecutorService cleaner;

    /** Creates a registry with the {@link #DEFAULT_TTL default TTL} and a system clock. */
    public ManifestRegistry() {
        this(DEFAULT_TTL, System::currentTimeMillis);
    }

    /**
     * Creates a registry with a custom TTL.
     *
     * @throws NullPointerException if {@code ttl} is {@code null}
     * @throws IllegalArgumentException if {@code ttl} is negative
     */
    public ManifestRegistry(Duration ttl) {
        this(ttl, System::currentTimeMillis);
    }

    /** Test hook: lets tests inject a deterministic clock to drive eviction. */
    ManifestRegistry(Duration ttl, TimeSource clock) {
        Objects.requireNonNull(ttl, "ttl");
        Objects.requireNonNull(clock, "clock");
        if (ttl.isNegative()) {
            throw new IllegalArgumentException("ttl must be non-negative, got " + ttl);
        }
        this.ttl = ttl;
        this.clock = clock;
    }

    /**
     * Stores {@code m} in the registry, replacing any prior entry with the same
     * {@link Manifest#manifestId()}.
     *
     * @return {@code m} unchanged, for caller chaining
     * @throws NullPointerException if {@code m} is {@code null}
     */
    public Manifest store(Manifest m) {
        Objects.requireNonNull(m, "manifest");
        if (closed.get()) {
            throw new IllegalStateException("ManifestRegistry is closed");
        }
        long now = clock.nowMillis();
        // Evict the oldest entry if we're at the cap. Cheap when not full; O(N) with the
        // current map when the cap is hit, which only happens on truly pathological burst
        // patterns (10k manifests in flight). Acceptable.
        if (entries.size() >= MAX_ENTRIES && !entries.containsKey(m.manifestId())) {
            UUID oldestKey = null;
            long oldestTs = Long.MAX_VALUE;
            for (Map.Entry<UUID, Entry> kv : entries.entrySet()) {
                long ts = kv.getValue().storedAt();
                if (ts < oldestTs) {
                    oldestTs = ts;
                    oldestKey = kv.getKey();
                }
            }
            if (oldestKey != null) {
                entries.remove(oldestKey);
                if (log.isDebugEnabled()) {
                    log.debug("ManifestRegistry: evicted oldest entry to stay at MAX_ENTRIES={}",
                              MAX_ENTRIES);
                }
            }
        }
        entries.put(m.manifestId(), new Entry(m, now));
        return m;
    }

    /**
     * Returns the manifest with {@code id} if it is present and has not yet expired. An expired
     * entry is treated as absent — but is not removed by this method (eviction is the explicit
     * responsibility of {@link #evictExpired()} so callers can reason about the cost).
     */
    public Optional<Manifest> get(UUID id) {
        if (id == null) {
            return Optional.empty();
        }
        Entry e = entries.get(id);
        if (e == null) {
            return Optional.empty();
        }
        if (isExpired(e, clock.nowMillis())) {
            return Optional.empty();
        }
        return Optional.of(e.manifest());
    }

    /**
     * Removes every entry whose age exceeds the configured TTL. Intended to be called either
     * manually (tests) or from a scheduled task (production). Returns the number of entries
     * actually evicted.
     */
    public int evictExpired() {
        long now = clock.nowMillis();
        int evicted = 0;
        for (Iterator<Map.Entry<UUID, Entry>> it = entries.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<UUID, Entry> kv = it.next();
            if (isExpired(kv.getValue(), now)) {
                it.remove();
                evicted++;
            }
        }
        if (evicted > 0 && log.isDebugEnabled()) {
            log.debug("ManifestRegistry: evicted {} expired manifest(s)", evicted);
        }
        return evicted;
    }

    /** @return current number of stored entries, including expired-but-not-yet-evicted ones. */
    public int size() {
        return entries.size();
    }

    /**
     * Starts a daemon thread that runs {@link #evictExpired()} periodically. Idempotent — a
     * second call after the first returns immediately. The cleanup thread is stopped by
     * {@link #close()}.
     *
     * @param period how often eviction runs; must be strictly positive
     */
    public synchronized void startBackgroundCleanup(Duration period) {
        Objects.requireNonNull(period, "period");
        if (period.isZero() || period.isNegative()) {
            throw new IllegalArgumentException("period must be > 0, got " + period);
        }
        if (closed.get()) {
            throw new IllegalStateException("ManifestRegistry is closed");
        }
        if (cleaner != null) {
            return;
        }
        ScheduledExecutorService exec = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "manifest-registry-cleanup");
            t.setDaemon(true);
            return t;
        });
        long ms = period.toMillis();
        exec.scheduleAtFixedRate(() -> {
            try {
                evictExpired();
            } catch (RuntimeException ex) {
                log.warn("ManifestRegistry: cleanup sweep failed: {}", ex.toString());
            }
        }, ms, ms, TimeUnit.MILLISECONDS);
        this.cleaner = exec;
    }

    /** Stops the background cleanup task (if started) and prevents further {@link #store}. */
    @Override
    public synchronized void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        ScheduledExecutorService c = cleaner;
        if (c != null) {
            c.shutdownNow();
            cleaner = null;
        }
    }

    private boolean isExpired(Entry e, long now) {
        // ttl == 0 means "never expire" — useful for tests that want to disable eviction.
        long ttlMs = ttl.toMillis();
        if (ttlMs == 0L) {
            return false;
        }
        return (now - e.storedAt()) >= ttlMs;
    }

    /** Test seam allowing virtual time. */
    @FunctionalInterface
    interface TimeSource {
        long nowMillis();
    }

    /**
     * One stored manifest, with the wall-clock time at which it was inserted. Kept package-private
     * so {@link ManifestRoutes} (which lives in this package) can introspect for diagnostics
     * without exposing internal state on the public API.
     */
    record Entry(Manifest manifest, long storedAt) {
        Entry {
            Objects.requireNonNull(manifest, "manifest");
        }
    }
}
