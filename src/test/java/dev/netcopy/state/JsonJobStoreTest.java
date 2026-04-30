package dev.netcopy.state;

import dev.netcopy.fs.ConflictPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JsonJobStoreTest {

    private static JobState samplePlanned(String id, long createdAt) {
        return new JobState(
            id,
            JobState.Direction.INBOUND,
            "http://192.168.1.10:7777",
            7778,
            JobState.BlobProtocol.TCP,
            "{\"manifestId\":\"abc\",\"entries\":[]}",
            0,
            "from-deb1/2026-04-29",
            ConflictPolicy.SKIP,
            4,
            8,
            JobState.JobLifecycle.PLANNED,
            createdAt,
            createdAt,
            null,
            null,
            null,
            JobState.CURRENT_SCHEMA_VERSION  // schemaVersion (v0.4.0+)
        );
    }

    @Test
    void create_generatesIdWhenBlank(@TempDir Path stateDir) {
        JsonJobStore store = new JsonJobStore(stateDir);
        String id = store.create(samplePlanned(null, 1_000L));
        assertNotNull(id);
        assertFalse(id.isBlank());
        assertTrue(Files.isRegularFile(stateDir.resolve("jobs").resolve(id + ".json")));
        // Re-creating with id=blank produces a different id.
        String id2 = store.create(samplePlanned("", 2_000L));
        assertNotEquals(id, id2);
    }

    @Test
    void create_keepsSuppliedId(@TempDir Path stateDir) {
        JsonJobStore store = new JsonJobStore(stateDir);
        String supplied = UUID.randomUUID().toString();
        JobState job = samplePlanned(supplied, 1_000L);
        String id = store.create(job);
        assertEquals(supplied, id);
        Optional<JobState> loaded = store.load(supplied);
        assertTrue(loaded.isPresent());
        assertEquals(supplied, loaded.orElseThrow().id());
    }

    @Test
    void roundTrip_createLoadSaveLoad(@TempDir Path stateDir) {
        JsonJobStore store = new JsonJobStore(stateDir);
        String id = store.create(samplePlanned(null, 1_000L));

        JobState after1 = store.load(id).orElseThrow();
        assertEquals(JobState.JobLifecycle.PLANNED, after1.state());
        assertEquals(JobState.Direction.INBOUND, after1.direction());
        assertEquals(JobState.BlobProtocol.TCP, after1.protocol());
        assertEquals(ConflictPolicy.SKIP, after1.conflictPolicy());
        assertNull(after1.completedAt());

        JobState mutated = new JobState(
            after1.id(),
            after1.direction(),
            after1.peerUrl(),
            after1.peerTcpPort(),
            after1.protocol(),
            after1.manifestJson(),
            after1.targetRootIdx(),
            after1.targetSubdir(),
            after1.conflictPolicy(),
            after1.fileParallelism(),
            after1.chunksPerFile(),
            JobState.JobLifecycle.COMPLETED,
            after1.createdAt(),
            5_000L,
            5_000L,
            4_000L,
            123_456L,
            JobState.CURRENT_SCHEMA_VERSION  // schemaVersion (v0.4.0+)
        );
        store.save(mutated);

        JobState after2 = store.load(id).orElseThrow();
        assertEquals(JobState.JobLifecycle.COMPLETED, after2.state());
        assertEquals(5_000L, after2.updatedAt());
        assertEquals(Long.valueOf(5_000L), after2.completedAt());
        assertEquals(Long.valueOf(4_000L), after2.totalDurationMs());
        assertEquals(Long.valueOf(123_456L), after2.avgThroughputBps());
    }

    @Test
    void load_missingReturnsEmpty(@TempDir Path stateDir) {
        JsonJobStore store = new JsonJobStore(stateDir);
        assertTrue(store.load("nope").isEmpty());
    }

    @Test
    void save_rejectsBlankId(@TempDir Path stateDir) {
        JsonJobStore store = new JsonJobStore(stateDir);
        assertThrows(IllegalArgumentException.class,
            () -> store.save(samplePlanned(null, 1_000L)));
        assertThrows(IllegalArgumentException.class,
            () -> store.save(samplePlanned("   ", 1_000L)));
    }

    @Test
    void listAll_returnsEverythingButTmp(@TempDir Path stateDir) throws IOException {
        JsonJobStore store = new JsonJobStore(stateDir);
        String a = store.create(samplePlanned(null, 1_000L));
        String b = store.create(samplePlanned(null, 2_000L));
        String c = store.create(samplePlanned(null, 3_000L));

        // Stray tmp file should be ignored.
        Path jobsDir = stateDir.resolve("jobs");
        Files.writeString(jobsDir.resolve("stale.json.tmp"), "{not json}");
        // Stray non-json file should also be ignored.
        Files.writeString(jobsDir.resolve("notes.txt"), "hello");

        List<JobState> all = store.listAll();
        assertEquals(3, all.size());
        List<String> ids = all.stream().map(JobState::id).sorted().toList();
        List<String> expected = Stream.of(a, b, c).sorted().toList();
        assertEquals(expected, ids);
    }

    @Test
    void listAll_createsJobsDirIfMissing(@TempDir Path stateDir) {
        // Construct against a state dir whose jobs/ does not yet exist; constructor
        // should create it. listAll should then succeed and return empty.
        JsonJobStore store = new JsonJobStore(stateDir);
        // Delete to simulate a manual rm between construction and listAll.
        Path jobsDir = stateDir.resolve("jobs");
        try {
            if (Files.exists(jobsDir)) {
                Files.delete(jobsDir);
            }
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        List<JobState> all = store.listAll();
        assertTrue(all.isEmpty());
        assertTrue(Files.isDirectory(jobsDir));
    }

    @Test
    void delete_removesOnlyStateFile(@TempDir Path stateDir) {
        JsonJobStore store = new JsonJobStore(stateDir);
        String id = store.create(samplePlanned(null, 1_000L));
        Path file = stateDir.resolve("jobs").resolve(id + ".json");
        assertTrue(Files.isRegularFile(file));
        store.delete(id);
        assertFalse(Files.exists(file));
        // Idempotent — second call must not throw.
        store.delete(id);
        // jobs dir still present
        assertTrue(Files.isDirectory(stateDir.resolve("jobs")));
    }

    @Test
    void atomicWrite_keepsPreviousVersionWhenInterrupted(@TempDir Path stateDir) throws IOException {
        // Simulates a crash between writing the .tmp and renaming it. The final
        // <id>.json must remain in its prior state — exactly what tmp+rename buys us.
        JsonJobStore store = new JsonJobStore(stateDir);
        String id = store.create(samplePlanned(null, 1_000L));
        Path file = stateDir.resolve("jobs").resolve(id + ".json");
        byte[] originalBytes = Files.readAllBytes(file);

        // Manually drop a stale tmp file as if a previous save crashed mid-flight.
        Path tmp = stateDir.resolve("jobs").resolve(id + ".json.tmp");
        Files.writeString(tmp, "PARTIAL_GARBAGE_NOT_VALID_JSON");

        // The final file is untouched: load() still returns the original record.
        Optional<JobState> loaded = store.load(id);
        assertTrue(loaded.isPresent());
        assertEquals(JobState.JobLifecycle.PLANNED, loaded.orElseThrow().state());
        assertEquals(originalBytes.length, Files.readAllBytes(file).length);

        // listAll skips the stale tmp and includes only the real state file.
        List<JobState> all = store.listAll();
        assertEquals(1, all.size());
        assertEquals(id, all.get(0).id());
    }

    @Test
    void save_overwritesAtomicallyWithoutRaisingOnExistingFile(@TempDir Path stateDir) {
        // Confirms the REPLACE_EXISTING path works (not just first-write CREATE).
        JsonJobStore store = new JsonJobStore(stateDir);
        String id = store.create(samplePlanned(null, 1_000L));
        for (int i = 0; i < 5; i++) {
            JobState current = store.load(id).orElseThrow();
            JobState next = new JobState(
                current.id(), current.direction(), current.peerUrl(),
                current.peerTcpPort(), current.protocol(), current.manifestJson(),
                current.targetRootIdx(), current.targetSubdir(), current.conflictPolicy(),
                current.fileParallelism(), current.chunksPerFile(),
                JobState.JobLifecycle.RUNNING,
                current.createdAt(), current.updatedAt() + 100,
                current.completedAt(), current.totalDurationMs(), current.avgThroughputBps(),
                JobState.CURRENT_SCHEMA_VERSION  // schemaVersion (v0.4.0+)
            );
            store.save(next);
        }
        assertEquals(JobState.JobLifecycle.RUNNING, store.load(id).orElseThrow().state());
    }
}
