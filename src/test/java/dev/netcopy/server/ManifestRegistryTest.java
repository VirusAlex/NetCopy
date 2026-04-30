package dev.netcopy.server;

import dev.netcopy.transfer.Manifest;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ManifestRegistryTest {

    private static Manifest emptyManifest() {
        return new Manifest(UUID.randomUUID(), 0, 0L, 0, List.of());
    }

    @Test
    void storeReturnsSameInstance() {
        ManifestRegistry registry = new ManifestRegistry();
        Manifest m = emptyManifest();
        assertSame(m, registry.store(m));
        assertEquals(1, registry.size());
    }

    @Test
    void getRetrievesStoredManifest() {
        ManifestRegistry registry = new ManifestRegistry();
        Manifest m = emptyManifest();
        registry.store(m);
        Optional<Manifest> got = registry.get(m.manifestId());
        assertTrue(got.isPresent());
        assertSame(m, got.get());
    }

    @Test
    void getOnUnknownIdIsEmpty() {
        ManifestRegistry registry = new ManifestRegistry();
        assertTrue(registry.get(UUID.randomUUID()).isEmpty());
    }

    @Test
    void getOnNullIdIsEmpty() {
        ManifestRegistry registry = new ManifestRegistry();
        assertTrue(registry.get(null).isEmpty());
    }

    @Test
    void storeReplacesEntryWithSameId() {
        ManifestRegistry registry = new ManifestRegistry();
        UUID id = UUID.randomUUID();
        Manifest first = new Manifest(id, 0, 100L, 1, List.of());
        Manifest second = new Manifest(id, 0, 200L, 2, List.of());
        registry.store(first);
        registry.store(second);
        assertEquals(1, registry.size());
        assertSame(second, registry.get(id).get());
    }

    @Test
    void evictExpiredRemovesOldEntries() {
        AtomicLong now = new AtomicLong(1_000_000L);
        ManifestRegistry registry = new ManifestRegistry(Duration.ofMillis(100), now::get);

        Manifest m = emptyManifest();
        registry.store(m);
        assertEquals(1, registry.size());

        // Just before TTL: still cached.
        now.addAndGet(99L);
        assertEquals(0, registry.evictExpired());
        assertTrue(registry.get(m.manifestId()).isPresent());

        // At/after TTL: evicted on the next sweep.
        now.addAndGet(2L);
        assertEquals(1, registry.evictExpired());
        assertEquals(0, registry.size());
        assertTrue(registry.get(m.manifestId()).isEmpty());
    }

    @Test
    void getReturnsEmptyForExpiredButNotYetEvictedEntry() {
        AtomicLong now = new AtomicLong(0L);
        ManifestRegistry registry = new ManifestRegistry(Duration.ofMillis(50), now::get);

        Manifest m = emptyManifest();
        registry.store(m);

        now.addAndGet(60L);
        // Entry remains in the map but get() filters it out.
        assertTrue(registry.get(m.manifestId()).isEmpty());
        assertEquals(1, registry.size());

        // After explicit eviction, the entry is physically removed.
        registry.evictExpired();
        assertEquals(0, registry.size());
    }

    @Test
    void zeroTtlNeverExpires() {
        AtomicLong now = new AtomicLong(0L);
        ManifestRegistry registry = new ManifestRegistry(Duration.ZERO, now::get);

        Manifest m = emptyManifest();
        registry.store(m);
        now.addAndGet(Long.MAX_VALUE / 2L);
        assertTrue(registry.get(m.manifestId()).isPresent());
        assertEquals(0, registry.evictExpired());
    }

    @Test
    void negativeTtlRejected() {
        assertThrows(IllegalArgumentException.class,
            () -> new ManifestRegistry(Duration.ofMillis(-1)));
    }

    @Test
    void closeStopsBackgroundCleanupAndPreventsStore() {
        ManifestRegistry registry = new ManifestRegistry();
        registry.startBackgroundCleanup(Duration.ofSeconds(1));
        registry.close();
        // Idempotent close — second invocation is a no-op.
        registry.close();
        assertThrows(IllegalStateException.class, () -> registry.store(emptyManifest()));
    }

    @Test
    void backgroundCleanupActuallyEvicts() throws InterruptedException {
        AtomicLong now = new AtomicLong(0L);
        ManifestRegistry registry = new ManifestRegistry(Duration.ofMillis(10), now::get);
        Manifest m = emptyManifest();
        registry.store(m);
        now.addAndGet(50L);

        registry.startBackgroundCleanup(Duration.ofMillis(20));

        // Poll briefly for the background cleaner to fire.
        long deadline = System.currentTimeMillis() + 2_000L;
        while (registry.size() > 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(10L);
        }
        assertEquals(0, registry.size(), "background cleanup did not evict in time");
        registry.close();
    }

    @Test
    void backgroundCleanupRequiresPositivePeriod() {
        ManifestRegistry registry = new ManifestRegistry();
        assertThrows(IllegalArgumentException.class,
            () -> registry.startBackgroundCleanup(Duration.ZERO));
        assertThrows(IllegalArgumentException.class,
            () -> registry.startBackgroundCleanup(Duration.ofMillis(-1)));
        registry.close();
    }

    @Test
    void backgroundCleanupIsIdempotent() {
        ManifestRegistry registry = new ManifestRegistry();
        registry.startBackgroundCleanup(Duration.ofSeconds(5));
        // Second call should not throw and should not start a second thread.
        registry.startBackgroundCleanup(Duration.ofSeconds(5));
        registry.close();
    }

    @Test
    void storeRejectsNull() {
        ManifestRegistry registry = new ManifestRegistry();
        assertThrows(NullPointerException.class, () -> registry.store(null));
    }

    @Test
    void defaultTtlIsTwentyFourHours() {
        // Public constant guard — ensures the documented default does not drift silently.
        assertEquals(Duration.ofHours(24), ManifestRegistry.DEFAULT_TTL);
    }

    @Test
    void manifestIsRetrievableAcrossManyStores() {
        ManifestRegistry registry = new ManifestRegistry();
        for (int i = 0; i < 50; i++) {
            Manifest m = emptyManifest();
            registry.store(m);
            assertNotNull(registry.get(m.manifestId()).orElse(null));
        }
        assertEquals(50, registry.size());
        assertFalse(registry.get(UUID.randomUUID()).isPresent());
    }
}
