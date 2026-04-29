package dev.netcopy.state;

import dev.netcopy.fs.ConflictPolicy;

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
    Long avgThroughputBps
) {
    public enum Direction { INBOUND, OUTBOUND }

    public enum BlobProtocol { HTTP, TCP }

    public enum JobLifecycle { PLANNED, RUNNING, PAUSED, COMPLETED, FAILED, CANCELLED }
}
