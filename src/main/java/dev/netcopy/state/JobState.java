package dev.netcopy.state;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import dev.netcopy.fs.ConflictPolicy;

import java.util.Locale;

/**
 * Persisted job descriptor. One JSON file per job lives in
 * {@code <state-dir>/jobs/<id>.json}.
 *
 * <p>Mutated rarely (created, lifecycle transitions, completion stats).
 * Per-chunk progress lives in sidecar files, not here.
 *
 * <p>{@code direction == OUTBOUND} jobs are not persisted by the puller side.
 * The field is kept in the schema for symmetry with future server-side bookkeeping
 * and for compatibility with the frozen contract in {@code interfaces.md}.
 *
 * <h2>Schema versioning</h2>
 * <p>The {@code schemaVersion} field declares the on-disk format generation. It is
 * always {@link #CURRENT_SCHEMA_VERSION} for newly-written files. A reader
 * confronted with a JSON file whose schemaVersion is HIGHER than the reader's
 * supported version is required to refuse it (the file was written by a future
 * release that may have changed semantics in incompatible ways). A reader seeing
 * schemaVersion 0 (the field absent — legacy v0.3.x files) treats it as schema 1.
 */
public record JobState(
    String id,
    Direction direction,
    String peerUrl,
    int peerTcpPort,
    BlobProtocol protocol,
    String manifestJson,
    int targetRootIdx,
    String targetSubdir,
    ConflictPolicy conflictPolicy,
    int fileParallelism,
    int chunksPerFile,
    JobLifecycle state,
    long createdAt,
    long updatedAt,
    Long completedAt,
    Long totalDurationMs,
    Long avgThroughputBps,
    /** On-disk schema generation; see class javadoc. {@link #CURRENT_SCHEMA_VERSION}
     *  for new writes, 0 if the JSON file came from a pre-schema (≤ v0.3.x) build —
     *  treated as schema 1 on read. */
    int schemaVersion
) {
    /** Bump together with any breaking change to the on-disk JSON shape. Readers MUST
     *  reject files whose {@code schemaVersion > CURRENT_SCHEMA_VERSION}. Bumps in this
     *  file are accompanied by a migration note in CHANGELOG.md. */
    public static final int CURRENT_SCHEMA_VERSION = 1;
    // ---- Enum wire format -------------------------------------------------------
    //
    // Each enum below uses @JsonValue + @JsonCreator to serialise/deserialise as
    // lowercase ("running", "tcp") rather than the Java constant name ("RUNNING",
    // "TCP"). This matches data-formats.md and, more importantly, matches what
    // the Web UI expects: the JS code does `t.state === 'running'`, not
    // `=== 'RUNNING'`. Serialising the bare enum name leaves the UI seeing every
    // transfer as still in 'planned' state and never marking it active.
    //
    // The JsonCreator accepts case-insensitively so JSON written by older versions
    // (uppercase) can still be read back during a rolling upgrade.

    public enum Direction {
        INBOUND, OUTBOUND;
        @JsonValue public String wire() { return name().toLowerCase(Locale.ROOT); }
        @JsonCreator public static Direction parse(String s) {
            return valueOf(s.toUpperCase(Locale.ROOT));
        }
    }

    public enum BlobProtocol {
        HTTP, TCP;
        @JsonValue public String wire() { return name().toLowerCase(Locale.ROOT); }
        @JsonCreator public static BlobProtocol parse(String s) {
            return valueOf(s.toUpperCase(Locale.ROOT));
        }
    }

    public enum JobLifecycle {
        PLANNED, RUNNING, PAUSED, COMPLETED, FAILED, CANCELLED;
        @JsonValue public String wire() { return name().toLowerCase(Locale.ROOT); }
        @JsonCreator public static JobLifecycle parse(String s) {
            return valueOf(s.toUpperCase(Locale.ROOT));
        }
    }
}
