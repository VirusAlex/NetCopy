package dev.netcopy.progress;

import java.util.List;

/**
 * Sealed hierarchy of in-process progress events published on {@link ProgressBus}.
 *
 * <p>Every event carries a {@code transferId} identifying the job it relates to and a
 * {@code timestamp} in epoch milliseconds. Records intentionally have no behaviour beyond
 * value semantics; serialization (JSON for the WebSocket transport) is the responsibility
 * of T2.7 and lives outside of this package.
 *
 * <p>The fixed set of {@code permits} below is part of the frozen contract documented in
 * {@code tasks/contracts/interfaces.md}; new variants must be added there before they can
 * appear here.
 */
public sealed interface ProgressEvent
    permits ProgressEvent.ManifestReady,
            ProgressEvent.TransferStarted,
            ProgressEvent.TransferProgress,
            ProgressEvent.ChunkCompleted,
            ProgressEvent.FileCompleted,
            ProgressEvent.FileSkipped,
            ProgressEvent.TransferPaused,
            ProgressEvent.TransferCompleted,
            ProgressEvent.TransferFailed,
            ProgressEvent.TransferRegistered,
            ProgressEvent.TransferDismissed {

    /** Identifier of the transfer this event belongs to. Never {@code null}. */
    String transferId();

    /** Event timestamp, epoch millis (typically {@link System#currentTimeMillis()}). */
    long timestamp();

    /** Manifest has been computed and is ready for the peer to start pulling. */
    record ManifestReady(
        String transferId,
        long timestamp,
        String manifestId,
        long totalBytes,
        int totalFiles
    ) implements ProgressEvent {}

    /** Transfer has switched from PLANNED to RUNNING. */
    record TransferStarted(
        String transferId,
        long timestamp,
        String protocol
    ) implements ProgressEvent {}

    /** Periodic aggregate progress snapshot for the whole transfer. */
    record TransferProgress(
        String transferId,
        long timestamp,
        long bytesDone,
        long totalBytes,
        int filesDone,
        int totalFiles,
        long currentThroughputBps,
        long avgThroughputBps,
        List<FileSnapshot> currentFiles
    ) implements ProgressEvent {}

    /** A single chunk has been received, verified and persisted. */
    record ChunkCompleted(
        String transferId,
        long timestamp,
        String fileId,
        int chunkIdx,
        long bytes
    ) implements ProgressEvent {}

    /** A file has been fully assembled, verified and atomically renamed into place. */
    record FileCompleted(
        String transferId,
        long timestamp,
        String fileId,
        String relPath,
        long size,
        String hashHex
    ) implements ProgressEvent {}

    /** A file was skipped (already present, conflict policy SKIP, etc). */
    record FileSkipped(
        String transferId,
        long timestamp,
        String fileId,
        String relPath,
        String reason
    ) implements ProgressEvent {}

    /** Transfer was paused (manually or by the scheduler). */
    record TransferPaused(
        String transferId,
        long timestamp,
        String reason
    ) implements ProgressEvent {}

    /** Transfer completed successfully. */
    record TransferCompleted(
        String transferId,
        long timestamp,
        long totalDurationMs,
        long avgThroughputBps,
        String protocol
    ) implements ProgressEvent {}

    /** Transfer terminated with a failure. */
    record TransferFailed(
        String transferId,
        long timestamp,
        String reason,
        String detail
    ) implements ProgressEvent {}

    /**
     * Per-file slice included in {@link TransferProgress#currentFiles()}.
     *
     * <p>{@code state} is one of {@code downloading} / {@code verifying} / etc. from the
     * puller's per-file machine. UI uses it to distinguish "still pulling bytes" from
     * "post-pull integrity check" — the latter can sit at 100 % bytes for tens of seconds
     * on multi-GiB files because SHA-256 streams the whole partial.
     *
     * <p>{@code verifyBytesDone} reports the number of bytes already streamed through the
     * full-file SHA-256 pass while {@code state == "verifying"}. {@code 0} otherwise. UI
     * renders a "verifying X% (a / b)" sub-progress so the user sees something moving while
     * the partial is hashed (~80–160 s on multi-GiB files at HDD read speed).
     */
    record FileSnapshot(
        String fileId,
        String relPath,
        long bytesDone,
        long size,
        String state,
        long verifyBytesDone
    ) {}

    /**
     * A new transfer has appeared on this side and the UI should populate a card for it
     * without polling. Published from {@code TransferEngine.start} and on {@code resume}
     * (so wildcard-subscribed clients connected after the initial start still see it).
     *
     * <p>Carries the minimum the UI needs to seed its card immediately: protocol, peer URL,
     * lifecycle state, and the manifest totals. Subsequent {@link TransferProgress} events
     * fill in the live numbers.
     */
    record TransferRegistered(
        String transferId,
        long timestamp,
        String state,
        String protocol,
        String peerUrl,
        long totalBytes,
        int totalFiles
    ) implements ProgressEvent {}

    /**
     * A transfer was permanently removed from the persistent store via
     * {@code DELETE /api/transfers/{id}}. Wildcard-subscribed clients use this to drop the
     * card from any open view, including a tab that didn't initiate the dismiss itself.
     */
    record TransferDismissed(
        String transferId,
        long timestamp
    ) implements ProgressEvent {}
}
