package dev.netcopy.transfer;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.netcopy.config.PathResolver;
import dev.netcopy.fs.ConflictPolicy;
import dev.netcopy.fs.ConflictResolver;
import dev.netcopy.fs.SafeFileOps;
import dev.netcopy.hash.HashCache;
import dev.netcopy.hash.HashMismatchException;
import dev.netcopy.progress.ProgressBus;
import dev.netcopy.progress.ProgressEvent;
import dev.netcopy.state.JobState;
import dev.netcopy.state.Sidecar;
import dev.netcopy.state.SidecarStore;
import dev.netcopy.state.SourceChangedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Per-job orchestrator. Runs on a single virtual thread (submitted by {@link TransferEngine});
 * forks one virtual thread per file (gated by {@code fileParallelism}) and one per chunk inside a
 * file (gated by {@code chunksPerFile}).
 *
 * <p>This class fulfils the role described in {@code tasks/wave4/T4.1-engine-and-routes.md} —
 * structured concurrency over files and chunks. We use {@link Executors#newThreadPerTaskExecutor}
 * with virtual threads instead of the still-preview {@code StructuredTaskScope} API; semantically
 * the two are equivalent for our use case (fork-join with all-or-nothing failure handling), and
 * the executor approach compiles on stock JDK 25 without {@code --enable-preview}.
 *
 * <h2>Lifecycle</h2>
 * <ul>
 *   <li>{@link #run()} flips the persisted job to {@link JobState.JobLifecycle#RUNNING},
 *       publishes {@link ProgressEvent.TransferStarted}, processes every entry in the manifest
 *       (creating directories, symlinks, and pulling files in parallel) and finally publishes
 *       {@link ProgressEvent.TransferCompleted} or {@link ProgressEvent.TransferFailed}
 *       depending on outcome.</li>
 *   <li>{@link #requestPause()} flips an internal flag; in-flight chunks finish, but no new
 *       files are forked. The job is persisted as {@link JobState.JobLifecycle#PAUSED}.</li>
 *   <li>{@link #requestCancel()} acts like pause but persists {@link JobState.JobLifecycle#CANCELLED}
 *       and also interrupts in-flight workers so the job stops promptly. Sidecars are kept.</li>
 * </ul>
 *
 * <h2>Cancel semantics</h2>
 * Cancellation does <strong>not</strong> remove on-disk state. A subsequent
 * {@link TransferEngine#resume(String)} call (or a new transfer targeting the same path) will
 * pick up the partial via the existing sidecar bitmap.
 */
final class Puller {

    private static final Logger log = LoggerFactory.getLogger(Puller.class);

    private final JobState jobInitial;
    private final String peerToken;
    private final ObjectMapper mapper;
    private final dev.netcopy.state.JobStore jobStore;
    private final SidecarStore sidecarStore;
    private final ProgressBus bus;
    private final PathResolver resolver;
    @SuppressWarnings("unused") // forward-compat: hashCache will let us short-circuit re-hashing.
    private final HashCache hashCache;

    private final AtomicBoolean pauseRequested = new AtomicBoolean();
    private final AtomicBoolean cancelRequested = new AtomicBoolean();

    /** Per-file progress snapshots, exposed to the engine for status reporting. */
    private final ConcurrentHashMap<String, FileProgress> fileProgress = new ConcurrentHashMap<>();

    private final ThroughputMeter meter = new ThroughputMeter();

    /** Per-job timing accumulator surfaced via {@code TransferStatus.metrics} so the UI can
     *  show "where did the time go" — source latency vs wire vs fsync. */
    private final dev.netcopy.metrics.ChunkMetrics chunkMetrics = new dev.netcopy.metrics.ChunkMetrics();

    /** Active blob puller, set inside {@link #run} once {@link #createBlobPuller} succeeds.
     *  Volatile because {@link #requestPause}/{@link #requestCancel} can read it from a
     *  different thread (engine event loop) and we want them to see the assignment. */
    private volatile BlobPuller activePuller;

    /** Exposed to {@link TransferEngine#buildStatus} via package-private getter; the engine
     *  inlines a snapshot into {@code TransferStatus.metrics}. */
    dev.netcopy.metrics.ChunkMetrics chunkMetrics() {
        return chunkMetrics;
    }

    /** Cadence of {@link ProgressEvent.TransferProgress} ticks (ms). The WebSocket layer caps
     *  per-(session, transferId) forwarding at 200 ms anyway, so 250 ms is a sensible upstream
     *  rate that gives the UI a near-real-time feel without flooding. */
    private static final long PROGRESS_TICK_MS = 250L;

    Puller(JobState jobInitial,
           String peerToken,
           ObjectMapper mapper,
           dev.netcopy.state.JobStore jobStore,
           SidecarStore sidecarStore,
           ProgressBus bus,
           PathResolver resolver,
           HashCache hashCache) {
        this.jobInitial = Objects.requireNonNull(jobInitial, "jobInitial");
        this.peerToken = Objects.requireNonNull(peerToken, "peerToken");
        this.mapper = Objects.requireNonNull(mapper, "mapper");
        this.jobStore = Objects.requireNonNull(jobStore, "jobStore");
        this.sidecarStore = Objects.requireNonNull(sidecarStore, "sidecarStore");
        this.bus = Objects.requireNonNull(bus, "bus");
        this.resolver = Objects.requireNonNull(resolver, "resolver");
        this.hashCache = Objects.requireNonNull(hashCache, "hashCache");
    }

    // ---------------------------------------------------------------------------------------------
    // Control hooks (called by TransferEngine on engine thread)
    // ---------------------------------------------------------------------------------------------

    void requestPause() {
        pauseRequested.set(true);
        // Aggressive abort: closing the BlobPuller closes its connection pool, which closes
        // every leased socket. In-flight FrameCodec.read calls bomb out with IOException so
        // chunk workers fail their current attempt; subsequent retries hit a closed pool and
        // give up after MAX_ATTEMPTS within ~1.5 s. The puller's outer drain loop then
        // notices pauseRequested and exits with Outcome.PAUSED. Without this, on a slow
        // (e.g. 100 Mbit) link the user-clicked Pause appears unresponsive for ~40-50 s
        // while in-flight chunks finish naturally.
        BlobPuller bp = activePuller;
        if (bp != null) {
            try { bp.close(); } catch (Exception ignored) { /* best-effort */ }
        }
    }

    void requestCancel() {
        cancelRequested.set(true);
        pauseRequested.set(true);
        BlobPuller bp = activePuller;
        if (bp != null) {
            try { bp.close(); } catch (Exception ignored) { /* best-effort */ }
        }
    }

    long currentThroughputBps() {
        return meter.currentBps();
    }

    long avgThroughputBps() {
        return meter.avgBps();
    }

    Map<String, FileProgress> snapshotFileProgress() {
        return Map.copyOf(fileProgress);
    }

    // ---------------------------------------------------------------------------------------------
    // run()
    // ---------------------------------------------------------------------------------------------

    /** Main entry point. Runs synchronously on the calling thread (a virtual thread from {@link TransferEngine}). */
    void run() {
        log.info("puller.run: starting job {} (protocol={}, peer={}, tcpPort={})",
                 jobInitial.id(), jobInitial.protocol(), jobInitial.peerUrl(), jobInitial.peerTcpPort());
        Manifest manifest;
        try {
            manifest = mapper.readValue(jobInitial.manifestJson(), Manifest.class);
        } catch (IOException e) {
            log.error("job {} has malformed manifestJson: {}", jobInitial.id(), e.toString());
            persistTerminal(jobInitial, JobState.JobLifecycle.FAILED);
            bus.publish(new ProgressEvent.TransferFailed(
                jobInitial.id(), System.currentTimeMillis(),
                "manifest_unreadable", e.getMessage()));
            return;
        }
        log.info("job {} manifest parsed: {} entries, {} bytes total",
                 jobInitial.id(), manifest.entries().size(), manifest.totalBytes());

        // Re-register the manifest with the source. The receiver's manifestJson is the
        // authoritative copy; the source-side ManifestRegistry is in-memory only and gets
        // wiped on every JVM/container restart. Without this re-register call, every Resume
        // after a source restart would have all REQUEST frames bounce with "manifest not
        // found" and the transfer would fail immediately. Soft-fail on errors: an older
        // source that doesn't expose this endpoint (404) might still have the manifest from
        // the original POST /api/manifest, in which case the pulls will work; if it doesn't,
        // the existing BlobNotFoundException path takes over with a clear message.
        try {
            registerManifestWithSource(jobInitial, manifest);
        } catch (RuntimeException ex) {
            log.warn("job {} could not re-register manifest with source ({}): {} — proceeding anyway",
                     jobInitial.id(), jobInitial.peerUrl(), ex.toString());
        }

        JobState job = persistTerminal(jobInitial, JobState.JobLifecycle.RUNNING);
        bus.publish(new ProgressEvent.ManifestReady(
            job.id(), System.currentTimeMillis(),
            manifest.manifestId().toString(), manifest.totalBytes(), manifest.totalFiles()));
        bus.publish(new ProgressEvent.TransferStarted(
            job.id(), System.currentTimeMillis(), protocolWireName(job.protocol())));

        BlobPuller puller;
        try {
            puller = createBlobPuller(job);
            // Make the puller visible to requestPause/requestCancel so they can force-close
            // its connection pool and abort in-flight reads instead of waiting for them to
            // drain naturally.
            activePuller = puller;
            log.info("job {} blob puller created ({})", job.id(), puller.getClass().getSimpleName());
        } catch (RuntimeException ex) {
            log.error("job {} cannot create blob puller: {}", job.id(), ex.toString());
            persistTerminal(job, JobState.JobLifecycle.FAILED);
            bus.publish(new ProgressEvent.TransferFailed(
                job.id(), System.currentTimeMillis(),
                "puller_init_failed", ex.getMessage()));
            return;
        }

        // Where files land: receiveRoots[targetRootIdx] / targetSubdir / <relPath>.
        Path targetBase;
        try {
            Path receiveRoot = resolver.receiveRoot(job.targetRootIdx());
            targetBase = (job.targetSubdir() == null || job.targetSubdir().isEmpty())
                ? receiveRoot
                : resolver.resolve(receiveRoot, job.targetSubdir());
        } catch (RuntimeException ex) {
            log.error("job {} target root resolution failed: {}", job.id(), ex.toString());
            try { puller.close(); } catch (Exception ignored) { /* best-effort */ }
            persistTerminal(job, JobState.JobLifecycle.FAILED);
            bus.publish(new ProgressEvent.TransferFailed(
                job.id(), System.currentTimeMillis(),
                "target_unresolved", ex.getMessage()));
            return;
        }

        // Pre-create the target subdir so subsequent file creates do not race.
        try {
            SafeFileOps.createDirectories(targetBase, resolver.receiveRoots());
        } catch (RuntimeException ex) {
            log.error("job {} cannot create target base {}: {}", job.id(), targetBase, ex.toString());
            try { puller.close(); } catch (Exception ignored) { /* best-effort */ }
            persistTerminal(job, JobState.JobLifecycle.FAILED);
            bus.publish(new ProgressEvent.TransferFailed(
                job.id(), System.currentTimeMillis(),
                "target_dir_failed", ex.getMessage()));
            return;
        }

        // Start the periodic TransferProgress publisher. The ticker reads fileProgress + the
        // throughput meter and publishes an aggregate event every PROGRESS_TICK_MS; without it,
        // the UI never observes per-chunk byte progress (the per-chunk ChunkCompleted event is
        // intentionally ignored by the UI to keep the wire chatty-free).
        AtomicBoolean tickerStop = new AtomicBoolean(false);
        Thread tickerThread = startProgressTicker(job, manifest, tickerStop);

        Outcome outcome;
        try {
            outcome = processManifest(job, manifest, puller, targetBase);
        } catch (RuntimeException ex) {
            // Defense-in-depth: processManifest is supposed to swallow per-file exceptions and
            // promote them to Outcome.FAILED, but if it ever leaks an unchecked exception (e.g.
            // RejectedExecutionException from a constrained CI executor, OutOfMemoryError-induced
            // wrappers, etc.) we must NOT leave the job stuck in RUNNING. Falling through to the
            // FAILED branch persists the terminal lifecycle and notifies subscribers.
            log.error("job {} processManifest leaked an unchecked exception: {}",
                job.id(), ex.toString(), ex);
            stopProgressTicker(tickerStop, tickerThread);
            try { puller.close(); } catch (Exception ignored) { /* best-effort */ }
            persistTerminal(job, JobState.JobLifecycle.FAILED);
            bus.publish(new ProgressEvent.TransferFailed(
                job.id(), System.currentTimeMillis(),
                "internal_error", ex.toString()));
            return;
        }

        stopProgressTicker(tickerStop, tickerThread);
        // One last snapshot so the UI sees the final-but-pre-terminal state (e.g. 100% bytesDone
        // before TransferCompleted fires).
        publishProgressSnapshot(job, manifest);
        try { puller.close(); } catch (Exception ignored) { /* best-effort */ }

        long durationMs = meter.durationMs();
        long avg = meter.avgBps();
        // Resume that finishes without pulling any new bytes (everything was already in the
        // bitmap; the run only re-hashed and renamed) leaves the meter empty: durationMs == 0,
        // avg == 0. Persisting those would clobber whatever this transfer measured in earlier
        // sessions — the UI would then show "0 B/s avg" on a card that finished at full speed
        // before. Preserve the previous values in that case.
        long persistDuration = durationMs;
        long persistAvg = avg;
        if (persistAvg == 0L && job.avgThroughputBps() != null && job.avgThroughputBps() > 0L) {
            persistAvg = job.avgThroughputBps();
        }
        if (persistDuration == 0L && job.totalDurationMs() != null && job.totalDurationMs() > 0L) {
            persistDuration = job.totalDurationMs();
        }
        switch (outcome) {
            case COMPLETED -> {
                JobState finalJob = withCompletion(job, persistDuration, persistAvg);
                jobStore.save(finalJob);
                bus.publish(new ProgressEvent.TransferCompleted(
                    job.id(), System.currentTimeMillis(),
                    persistDuration, persistAvg, protocolWireName(job.protocol())));
            }
            case PAUSED -> {
                persistTerminal(job, JobState.JobLifecycle.PAUSED);
                bus.publish(new ProgressEvent.TransferPaused(
                    job.id(), System.currentTimeMillis(), "user"));
            }
            case CANCELLED -> {
                persistTerminal(job, JobState.JobLifecycle.CANCELLED);
                bus.publish(new ProgressEvent.TransferPaused(
                    job.id(), System.currentTimeMillis(), "cancelled"));
            }
            case FAILED -> {
                persistTerminal(job, JobState.JobLifecycle.FAILED);
                // Specific TransferFailed event was already emitted from the failing pullFile.
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Manifest processing — files in parallel via virtual-thread executor.
    // ---------------------------------------------------------------------------------------------

    private Outcome processManifest(JobState job, Manifest manifest, BlobPuller puller, Path targetBase) {
        // Count of files that failed permanently (after retries). Any non-zero count promotes the
        // overall job to FAILED.
        AtomicLong failedFiles = new AtomicLong();

        ExecutorService fileExecutor = Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual().name("netcopy-file-", 0L).factory());
        Semaphore fileLimit = new Semaphore(Math.max(1, job.fileParallelism()));

        List<Future<?>> futures = new ArrayList<>(manifest.entries().size());

        try {
            for (Manifest.Entry entry : manifest.entries()) {
                if (cancelRequested.get() || pauseRequested.get()) {
                    // Stop forking — already-running tasks will drain naturally.
                    break;
                }
                switch (entry.type()) {
                    case DIR -> {
                        try {
                            Path dirAbs = targetBase.resolve(entry.relPath()).normalize();
                            SafeFileOps.createDirectories(dirAbs, resolver.receiveRoots());
                        } catch (RuntimeException ex) {
                            log.warn("job {} createDirectory {} failed: {}",
                                job.id(), entry.relPath(), ex.toString());
                        }
                    }
                    case SYMLINK -> {
                        try {
                            Path linkAbs = targetBase.resolve(entry.relPath()).normalize();
                            // Ensure parent dir exists.
                            Path parent = linkAbs.getParent();
                            if (parent != null) {
                                SafeFileOps.createDirectories(parent, resolver.receiveRoots());
                            }
                            if (!Files.exists(linkAbs)) {
                                SafeFileOps.createSymbolicLink(linkAbs, entry.target());
                            }
                        } catch (RuntimeException ex) {
                            log.warn("job {} createSymbolicLink {} failed: {}",
                                job.id(), entry.relPath(), ex.toString());
                        }
                    }
                    case FILE -> {
                        Manifest.Entry e = entry;
                        markFile(e, "pending", 0L, null);
                        Future<?> f = fileExecutor.submit(() -> {
                            if (cancelRequested.get() || pauseRequested.get()) {
                                return;
                            }
                            try {
                                fileLimit.acquire();
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                return;
                            }
                            try {
                                pullFile(job, manifest, e, puller, targetBase);
                            } catch (Throwable t) {
                                // If pause/cancel forcibly aborted the puller's connection
                                // pool mid-pull, IOException propagates here — but it's not a
                                // genuine failure: bytes already on disk are intact (positional
                                // writes), just not all chunks completed. Don't pretend the
                                // file failed; mark it back to "pending" so the next resume
                                // sees it as a regular incomplete file.
                                if (cancelRequested.get() || pauseRequested.get()) {
                                    markFile(e, "pending", currentBytesDone(e), null);
                                } else {
                                    failedFiles.incrementAndGet();
                                    markFile(e, "failed", currentBytesDone(e), null);
                                    log.warn("job {} file {} failed: {}",
                                        job.id(), e.relPath(), t.toString());
                                    bus.publish(new ProgressEvent.FileSkipped(
                                        job.id(), System.currentTimeMillis(),
                                        e.id(), e.relPath(), "error: " + t.toString()));
                                }
                            } finally {
                                fileLimit.release();
                            }
                        });
                        futures.add(f);
                    }
                }
            }
        } finally {
            // Wait for everything to drain.
            fileExecutor.shutdown();
            for (Future<?> f : futures) {
                try {
                    f.get();
                } catch (Exception ignored) {
                    // Per-file errors are already accounted for via failedFiles.
                }
            }
        }

        if (cancelRequested.get()) {
            return Outcome.CANCELLED;
        }
        if (pauseRequested.get()) {
            return Outcome.PAUSED;
        }
        if (failedFiles.get() > 0) {
            bus.publish(new ProgressEvent.TransferFailed(
                job.id(), System.currentTimeMillis(),
                "files_failed", failedFiles.get() + " file(s) failed"));
            return Outcome.FAILED;
        }
        return Outcome.COMPLETED;
    }

    // ---------------------------------------------------------------------------------------------
    // Single-file pull, with chunk-level parallelism.
    // ---------------------------------------------------------------------------------------------

    private void pullFile(JobState job, Manifest manifest, Manifest.Entry entry,
                          BlobPuller puller, Path targetBase) throws IOException, InterruptedException {

        // Per-file trace at DEBUG so a 1k-file transfer doesn't drown INFO logs in
        // 1k+ "pullFile relPath=..." lines. Job-level lifecycle events (start, pause,
        // complete) keep INFO level so an operator can scan the log at a glance.
        if (log.isDebugEnabled()) {
            log.debug("job {} pullFile: relPath={} size={} chunks={}",
                      job.id(), entry.relPath(), entry.size(),
                      entry.chunks() != null ? entry.chunks().size() : 0);
        }

        Path targetAbs = targetBase.resolve(entry.relPath()).normalize();
        Path parent = targetAbs.getParent();
        if (parent != null) {
            SafeFileOps.createDirectories(parent, resolver.receiveRoots());
        }

        // SKIP policy: if the target already exists, don't download.
        if (job.conflictPolicy() == ConflictPolicy.SKIP) {
            Path resolved = ConflictResolver.resolve(targetAbs, ConflictPolicy.SKIP);
            if (resolved == null) {
                markFile(entry, "skipped", entry.size(), null);
                bus.publish(new ProgressEvent.FileSkipped(
                    job.id(), System.currentTimeMillis(),
                    entry.id(), entry.relPath(), "target_exists"));
                return;
            }
        }

        SidecarStore.FileMeta source = new SidecarStore.FileMeta(
            entry.relPath(), entry.size(), entry.mtime(), null);
        Sidecar sidecar;
        try {
            sidecar = sidecarStore.createOrOpen(targetAbs, entry.size(), entry.chunks(), source);
        } catch (SourceChangedException sce) {
            log.warn("source-changed for {} (relPath={}): {}", targetAbs, entry.relPath(), sce.getMessage());
            markFile(entry, "failed", 0L, null);
            bus.publish(new ProgressEvent.TransferFailed(
                job.id(), System.currentTimeMillis(),
                "source_changed", entry.relPath() + ": " + sce.getMessage()));
            throw sce;
        }

        markFile(entry, "downloading", currentBytesDone(entry), null);

        try {
            String manifestId = manifest.manifestId().toString();
            // Pre-account already-completed bytes (if resuming).
            long alreadyDoneBytes = computeAlreadyDoneBytes(entry, sidecar);
            updateBytesDone(entry, alreadyDoneBytes);

            // Build the list of pending chunks; skip ones that are already in the bitmap.
            List<SidecarStore.Chunk> pending = new ArrayList<>(entry.chunks().size());
            for (SidecarStore.Chunk c : entry.chunks()) {
                if (!sidecar.bitmap().get(c.idx())) {
                    pending.add(c);
                }
            }

            if (!pending.isEmpty()) {
                pullChunksInParallel(job, entry, manifestId, sidecar, puller, pending);
            }

            if (cancelRequested.get() || pauseRequested.get()) {
                // Closing-and-leaving sidecar so we can resume later.
                sidecarStore.close(sidecar);
                return;
            }

            if (!sidecarStore.isComplete(sidecar)) {
                throw new IOException("file " + entry.relPath() + " did not complete (some chunks still missing)");
            }

            // Verifying phase: stream-hash the partial. Channels must be closed first or
            // FileFinalizer will trip on Windows atomic rename.
            markFile(entry, "verifying", entry.size(), null);
            updateVerifyBytesDone(entry, 0L);
            sidecarStore.close(sidecar);

            // Tee the hashing loop's progress through the same fileProgress map the live ticker
            // reads, so currentFiles[].verifyBytesDone climbs from 0 → size while we hash.
            // Multi-GiB files' SHA-256 pass takes 80–160 s on HDD — without this the UI sits
            // at "verifying X" for that whole time looking like a hang.
            byte[] computedHash = hashFile(sidecar.partial(),
                bytesHashed -> updateVerifyBytesDone(entry, bytesHashed));

            // Conflict resolution: pick the actual on-disk path (may differ from targetAbs for RENAME).
            Path actualTarget = targetAbs;
            if (job.conflictPolicy() == ConflictPolicy.RENAME) {
                actualTarget = ConflictResolver.resolve(targetAbs, ConflictPolicy.RENAME);
                if (actualTarget == null) {
                    // Should not happen — RENAME always picks a slot.
                    actualTarget = targetAbs;
                }
            }

            FileFinalizer.FinalizeResult fr = FileFinalizer.finalize(
                sidecar, actualTarget, job.conflictPolicy(), computedHash);

            markFile(entry, "done", entry.size(), fr.hashHex());
            bus.publish(new ProgressEvent.FileCompleted(
                job.id(), System.currentTimeMillis(),
                entry.id(), entry.relPath(), entry.size(), fr.hashHex()));
        } catch (HashMismatchException hme) {
            // Full-file hash mismatch: at least one chunk on disk is bad even though its
            // per-chunk verify passed at pull time (silent disk corruption between fsync and
            // the verify pass, or the partial got tampered with externally).
            //
            // Selective re-verify: hash every chunk's bytes from disk and compare against the
            // XXH3 we persisted in markChunkDone (chunks.hashes). Clear only the bitmap bits
            // whose chunk doesn't match — Resume then re-pulls only the actually-bad chunks
            // instead of the whole file. Critical for multi-GiB files where wiping everything
            // would cost hours of bandwidth to fix one bad chunk.
            //
            // Fallback: if the sidecar predates v0.2.5 (no chunks.hashes file) or any single
            // chunk's persisted hash is unrecoverable, we wipe every bit so Resume at least
            // makes progress. The verify-loop pattern (resume → all bits set → no chunks pull
            // → re-verify → fail again) is what we're avoiding either way.
            log.warn("file {} finalize hash mismatch: {}; locating bad chunks via on-disk re-verify",
                     entry.relPath(), hme.toString());
            try {
                int cleared = selectiveBitmapClearOnMismatch(sidecar, entry);
                log.warn("file {}: cleared {} bit(s); resume will re-pull only those chunks",
                         entry.relPath(), cleared);
            } catch (RuntimeException | IOException reEx) {
                log.warn("selective re-verify failed for {} ({}); falling back to full wipe",
                         entry.relPath(), reEx.toString());
                try {
                    dev.netcopy.state.ChunkBitmap b = sidecar.bitmap();
                    int n = b.total();
                    for (int i = 0; i < n; i++) b.clear(i);
                    b.flush();
                } catch (RuntimeException ignored) { /* swallow — we already log */ }
            }
            try { sidecarStore.close(sidecar); } catch (RuntimeException ignored) { /* best-effort */ }
            throw hme;
        } catch (RuntimeException | IOException | InterruptedException ex) {
            try { sidecarStore.close(sidecar); } catch (RuntimeException ignored) { /* best-effort */ }
            throw ex;
        }
    }

    private void pullChunksInParallel(JobState job, Manifest.Entry entry, String manifestId,
                                      Sidecar sidecar, BlobPuller puller,
                                      List<SidecarStore.Chunk> pending)
        throws IOException, InterruptedException {

        ChunkWorker worker = new ChunkWorker(puller, sidecarStore, bus, meter,
                                             chunkMetrics, job.id(), manifestId);

        ExecutorService chunkExec = Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual().name("netcopy-chunk-" + entry.id() + "-", 0L).factory());
        Semaphore chunkLimit = new Semaphore(Math.max(1, job.chunksPerFile()));
        CountDownLatch latch = new CountDownLatch(pending.size());
        AtomicLong firstFailure = new AtomicLong(-1L);
        // Holders for the actual exception & message — AtomicReference would do, kept primitive
        // here to keep field count low.
        java.util.concurrent.atomic.AtomicReference<Throwable> errorRef = new java.util.concurrent.atomic.AtomicReference<>();

        try {
            for (SidecarStore.Chunk c : pending) {
                if (cancelRequested.get() || pauseRequested.get()) {
                    // Mark every still-not-forked chunk as 'completed' for the latch so we can drain.
                    latch.countDown();
                    continue;
                }
                chunkExec.execute(() -> {
                    try {
                        if (cancelRequested.get() || pauseRequested.get()) {
                            return;
                        }
                        chunkLimit.acquire();
                        try {
                            worker.execute(sidecar, entry.id(), c.idx());
                            // bytesDone is now updated incrementally by the BlobPuller's
                            // bytes-observer wired up in createBlobPuller; we used to add
                            // chunk.len here on completion, which made the UI freeze for
                            // ~40 s waiting for the first chunk to land.
                        } finally {
                            chunkLimit.release();
                        }
                    } catch (Throwable t) {
                        if (firstFailure.compareAndSet(-1L, System.currentTimeMillis())) {
                            errorRef.set(t);
                        }
                    } finally {
                        latch.countDown();
                    }
                });
            }
            latch.await();
        } finally {
            chunkExec.shutdown();
        }

        Throwable err = errorRef.get();
        if (err != null) {
            if (err instanceof IOException io) throw io;
            if (err instanceof InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw ie;
            }
            if (err instanceof RuntimeException re) throw re;
            throw new IOException("chunk worker failed", err);
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Progress publishing
    // ---------------------------------------------------------------------------------------------

    private Thread startProgressTicker(JobState job, Manifest manifest, AtomicBoolean stop) {
        Thread t = Thread.ofVirtual()
            .name("netcopy-progress-" + job.id())
            .start(() -> {
                while (!stop.get()) {
                    try {
                        Thread.sleep(PROGRESS_TICK_MS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    if (stop.get()) {
                        return;
                    }
                    try {
                        publishProgressSnapshot(job, manifest);
                    } catch (RuntimeException ex) {
                        // Don't let a transient publish failure kill the ticker.
                        log.debug("progress ticker publish failed for job {}: {}",
                            job.id(), ex.toString());
                    }
                }
            });
        return t;
    }

    private void stopProgressTicker(AtomicBoolean stop, Thread tickerThread) {
        stop.set(true);
        if (tickerThread != null) {
            tickerThread.interrupt();
            try {
                tickerThread.join(500L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Snapshots current per-file progress + throughput meter into a single {@link
     *  ProgressEvent.TransferProgress} and publishes it. Safe to call from any thread. */
    private void publishProgressSnapshot(JobState job, Manifest manifest) {
        long bytesDoneTotal = 0L;
        int filesDoneTotal = 0;
        List<ProgressEvent.FileSnapshot> active = new ArrayList<>();
        for (Manifest.Entry e : manifest.entries()) {
            if (e.type() != Manifest.EntryType.FILE) continue;
            FileProgress fp = fileProgress.get(e.id());
            long bytesDone;
            String state;
            if (fp != null) {
                bytesDone = fp.bytesDone();
                state = fp.state();
            } else {
                bytesDone = 0L;
                state = "pending";
            }
            bytesDoneTotal += bytesDone;
            if ("done".equals(state) || "skipped".equals(state) || "failed".equals(state)) {
                filesDoneTotal += 1;
            } else if ("downloading".equals(state) || "verifying".equals(state)) {
                long verifyDone = (fp != null) ? fp.verifyBytesDone() : 0L;
                active.add(new ProgressEvent.FileSnapshot(
                    e.id(), e.relPath(), bytesDone, e.size(), state, verifyDone));
            }
        }
        bus.publish(new ProgressEvent.TransferProgress(
            job.id(), System.currentTimeMillis(),
            bytesDoneTotal, manifest.totalBytes(),
            filesDoneTotal, manifest.totalFiles(),
            meter.currentBps(), meter.avgBps(),
            List.copyOf(active)));
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private BlobPuller createBlobPuller(JobState job) {
        // Live-progress observer fired by the puller per inbound DATA frame / read() call.
        // Feeds the throughput meter (so currentBps tracks the wire instead of jumping in
        // chunk-completion bursts) and the per-file bytesDone counter (so the UI's progress
        // bar moves during the first chunk's lifetime instead of staying at 0 for ~40 s).
        // Retry caveat: ChunkWorker re-pulls the same range on hash/IO failure, so a chunk
        // that succeeds on attempt 2 will have its bytes observed twice. addBytesDoneByFileId
        // clamps at the file size to keep the UI sane.
        java.util.function.BiConsumer<String, Long> bytesObserver = (fileId, delta) -> {
            if (delta == null || delta <= 0L) return;
            meter.onBytes(delta);
            addBytesDoneByFileId(fileId, delta);
        };
        return switch (job.protocol()) {
            case HTTP -> new HttpBlobPuller(URI.create(job.peerUrl()), peerToken, bytesObserver);
            case TCP -> {
                String host = URI.create(job.peerUrl()).getHost();
                if (host == null) {
                    throw new IllegalArgumentException("peerUrl has no host: " + job.peerUrl());
                }
                // Pool sized to the GLOBAL chunk-worker concurrency, not per-file. The puller
                // can have up to `fileParallelism × chunksPerFile` chunk workers running at
                // once (each file gets its own chunk semaphore but all files share the
                // BlobPuller's connection pool). Pre-v0.4.1 the pool was sized to just
                // `chunksPerFile`, so with the defaults 8×4=32 chunk workers were competing
                // for 8 sockets and the Performance modal's "pool acquire wait" sat at
                // p50 ~280ms — a quarter of every chunk's wall clock. Multiplying out gives
                // us a 1:1 socket-per-worker ratio with no contention. The TCP server's
                // MAX_CONCURRENT_CONNECTIONS=1024 cap is well above any sensible product.
                int poolSize = Math.max(1, job.chunksPerFile())
                             * Math.max(1, job.fileParallelism());
                yield new TcpBlobPuller(host, job.peerTcpPort(), peerToken,
                    poolSize, bytesObserver);
            }
        };
    }

    /** Adds {@code delta} bytes to the running total for {@code fileId}, clamped at the file's
     *  declared size so retried chunks (which see their bytes observed more than once) don't
     *  push the displayed progress past 100%. */
    private void addBytesDoneByFileId(String fileId, long delta) {
        if (fileId == null || delta <= 0L) return;
        fileProgress.computeIfPresent(fileId, (k, prev) -> {
            long cap = prev.size();
            long target = Math.min(cap, prev.bytesDone() + delta);
            if (target == prev.bytesDone()) {
                return prev;
            }
            return new FileProgress(prev.fileId(), prev.relPath(), prev.size(),
                                    target, prev.state(), prev.hashHex());
        });
    }

    /**
     * Streams every byte of {@code partial} through SHA-256 and returns the 32-byte digest.
     * Used as the "expected" hash supplied to {@link FileFinalizer}: chunk-level XXH3-128
     * hashes verify each chunk on arrival, and this full-file pass acts as defense-in-depth
     * against post-fsync corruption (silent disk errors between chunk fsync and finalize).
     *
     * <p>SHA-256 not XXH3-128 because the project's {@code Xxh3Hasher} buffers every byte into
     * a {@code ByteArrayOutputStream} — designed for ≤ 32 MiB chunks per its own javadoc — and
     * the {@code zero-allocation-hashing} library doesn't expose a streaming xxh128 API. A
     * 24 GiB file blows past Java's ~2 GiB array size limit and trips an OutOfMemoryError
     * during finalize. {@link java.security.MessageDigest} is built into the JDK, has a true
     * streaming API, and is more than fast enough for a defense-in-depth check.
     */
    /**
     * On full-file hash mismatch, walk every chunk in the plan and compare its on-disk
     * XXH3-128 against the digest persisted in {@code chunks.hashes} when the chunk first
     * landed. Bits whose chunk's current hash differs (or whose persisted hash is missing
     * entirely — meaning we can't tell, so we have to assume bad) are cleared so a future
     * Resume re-pulls those chunks. Unmodified chunks keep their bit and don't need a
     * round-trip over the network.
     *
     * @return how many bits were actually cleared. Throws {@link IOException} for hard
     *         I/O errors reading the partial — the caller wraps that into a wipe-all
     *         fallback so the user is never left in a "stuck" state.
     */
    private int selectiveBitmapClearOnMismatch(dev.netcopy.state.Sidecar sidecar,
                                               Manifest.Entry entry) throws IOException {
        dev.netcopy.state.ChunkBitmap bitmap = sidecar.bitmap();
        int cleared = 0;
        java.util.List<dev.netcopy.state.SidecarStore.Chunk> plan = sidecar.meta().plan();
        try (FileChannel fc = FileChannel.open(sidecar.partial(), StandardOpenOption.READ)) {
            for (dev.netcopy.state.SidecarStore.Chunk c : plan) {
                int idx = c.idx();
                if (!bitmap.get(idx)) {
                    // Already not-done — Resume would pull it anyway; nothing to do.
                    continue;
                }
                java.util.Optional<byte[]> expected = sidecarStore.chunkHash(sidecar, idx);
                if (expected.isEmpty()) {
                    // Pre-v0.2.5 sidecar or unreadable hash slot. We can't tell whether the
                    // chunk is good — clear its bit so resume re-pulls it (safe default).
                    bitmap.clear(idx);
                    cleared++;
                    continue;
                }
                byte[] actual = hashRangeOnDisk(fc, c.offset(), c.len());
                if (!java.util.Arrays.equals(actual, expected.get())) {
                    bitmap.clear(idx);
                    cleared++;
                }
            }
        }
        bitmap.flush();
        return cleared;
    }

    /** Hashes {@code [offset, offset+length)} of {@code fc} with XXH3-128. Streams in
     *  256 KiB chunks; total heap footprint per call is one buffer of that size. */
    private static byte[] hashRangeOnDisk(FileChannel fc, long offset, long length)
        throws IOException {
        dev.netcopy.hash.Xxh3Hasher h = new dev.netcopy.hash.Xxh3Hasher();
        if (length == 0) return h.digest();
        ByteBuffer buf = ByteBuffer.allocate(256 * 1024);
        long pos = offset;
        long remaining = length;
        while (remaining > 0) {
            int wanted = (int) Math.min(buf.capacity(), remaining);
            buf.clear();
            buf.limit(wanted);
            int got = fc.read(buf, pos);
            if (got < 0) {
                throw new java.io.EOFException("unexpected EOF reading partial at offset=" + pos);
            }
            if (got == 0) continue;
            buf.flip();
            h.update(buf);
            pos += got;
            remaining -= got;
        }
        return h.digest();
    }

    private static byte[] hashFile(Path partial,
                                   java.util.function.LongConsumer onBytesHashed)
        throws IOException {
        java.security.MessageDigest md;
        try {
            md = java.security.MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException e) {
            // SHA-256 is mandated by every Java SE platform; this can't happen on a real JVM.
            throw new IllegalStateException("SHA-256 missing from JDK", e);
        }
        long total = 0L;
        try (FileChannel ch = FileChannel.open(partial, StandardOpenOption.READ)) {
            ByteBuffer buf = ByteBuffer.allocate(256 * 1024);
            while (true) {
                buf.clear();
                int n = ch.read(buf);
                if (n < 0) break;
                if (n == 0) continue;
                buf.flip();
                md.update(buf);
                total += n;
                if (onBytesHashed != null) {
                    try { onBytesHashed.accept(total); } catch (RuntimeException ignored) { /* swallow */ }
                }
            }
        }
        return md.digest();
    }

    private static long computeAlreadyDoneBytes(Manifest.Entry entry, Sidecar sidecar) {
        long sum = 0L;
        for (SidecarStore.Chunk c : entry.chunks()) {
            if (sidecar.bitmap().get(c.idx())) {
                sum += c.len();
            }
        }
        return sum;
    }

    private void markFile(Manifest.Entry e, String state, long bytesDone, String hashHex) {
        fileProgress.put(e.id(), new FileProgress(e.id(), e.relPath(), e.size(), bytesDone, state, hashHex));
    }

    private void updateBytesDone(Manifest.Entry e, long bytesDone) {
        fileProgress.compute(e.id(), (k, prev) -> {
            String state = prev == null ? "downloading" : prev.state();
            String hash = prev == null ? null : prev.hashHex();
            long verify = prev == null ? 0L : prev.verifyBytesDone();
            return new FileProgress(e.id(), e.relPath(), e.size(), bytesDone, state, hash, verify);
        });
    }

    /** Updates the cumulative bytes hashed for the file's verify pass. Fed from the SHA-256
     *  streaming loop in {@link #hashFile} so the UI's "verifying 47%" indicator climbs
     *  smoothly instead of staying static for the duration of the full-file integrity check. */
    private void updateVerifyBytesDone(Manifest.Entry e, long bytesHashed) {
        fileProgress.compute(e.id(), (k, prev) -> {
            if (prev == null) {
                return new FileProgress(e.id(), e.relPath(), e.size(), e.size(),
                                        "verifying", null, bytesHashed);
            }
            return new FileProgress(prev.fileId(), prev.relPath(), prev.size(),
                                    prev.bytesDone(), prev.state(), prev.hashHex(),
                                    bytesHashed);
        });
    }

    /** Adds {@code delta} bytes to the running total for {@code e}. Safe under concurrent calls. */
    private void addBytesDone(Manifest.Entry e, long delta) {
        fileProgress.compute(e.id(), (k, prev) -> {
            long newDone = (prev == null ? 0L : prev.bytesDone()) + delta;
            String state = prev == null ? "downloading" : prev.state();
            String hash = prev == null ? null : prev.hashHex();
            return new FileProgress(e.id(), e.relPath(), e.size(), newDone, state, hash);
        });
    }

    private long currentBytesDone(Manifest.Entry e) {
        FileProgress fp = fileProgress.get(e.id());
        return fp == null ? 0L : fp.bytesDone();
    }

    private JobState persistTerminal(JobState job, JobState.JobLifecycle target) {
        long now = System.currentTimeMillis();
        // NB: spelled out as an if/else (rather than a ternary) because a ternary mixing a
        // primitive `long` with a boxed `Long` triggers JLS §15.25.2 numeric promotion, which
        // unboxes the `Long` operand. When `job.completedAt()` is null (the normal case until
        // the job actually completes), that auto-unboxing throws NullPointerException — which is
        // exactly the bug that left transfers stuck in PLANNED.
        Long completedAt;
        if (target == JobState.JobLifecycle.COMPLETED) {
            completedAt = now;
        } else {
            completedAt = job.completedAt();
        }
        JobState updated = new JobState(
            job.id(), job.direction(), job.peerUrl(), job.peerTcpPort(), job.protocol(),
            job.manifestJson(), job.targetRootIdx(), job.targetSubdir(),
            job.conflictPolicy(), job.fileParallelism(), job.chunksPerFile(),
            target,
            job.createdAt(), now, completedAt,
            job.totalDurationMs(), job.avgThroughputBps(),
            JobState.CURRENT_SCHEMA_VERSION  // schemaVersion (v0.4.0+)
        );
        try {
            jobStore.save(updated);
        } catch (UncheckedIOException ex) {
            log.warn("failed to persist {} for job {}: {}", target, job.id(), ex.toString());
        }
        return updated;
    }

    private JobState withCompletion(JobState job, long durationMs, long avgBps) {
        long now = System.currentTimeMillis();
        return new JobState(
            job.id(), job.direction(), job.peerUrl(), job.peerTcpPort(), job.protocol(),
            job.manifestJson(), job.targetRootIdx(), job.targetSubdir(),
            job.conflictPolicy(), job.fileParallelism(), job.chunksPerFile(),
            JobState.JobLifecycle.COMPLETED,
            job.createdAt(), now, now,
            durationMs, avgBps,
            JobState.CURRENT_SCHEMA_VERSION  // schemaVersion (v0.4.0+)
        );
    }

    private static String protocolWireName(JobState.BlobProtocol p) {
        return switch (p) {
            case HTTP -> "http";
            case TCP -> "tcp";
        };
    }

    /**
     * POSTs the current manifest JSON to {@code <peerUrl>/api/manifest/register} so the source
     * has a guaranteed-fresh entry in its in-memory {@link dev.netcopy.server.ManifestRegistry},
     * even if the source process was restarted since the manifest was originally planned. Uses
     * a short-lived HttpClient because this is a one-shot call per job start.
     *
     * <p>Soft-fails: every outcome other than 2xx is logged at WARN and we continue. The pull
     * loop has its own {@code BlobNotFoundException} path that surfaces whatever the source
     * actually says when it can't find the manifest, which gives the user a clearer signal
     * than failing fast here.
     */
    private void registerManifestWithSource(JobState job, Manifest manifest) {
        java.net.URI base = java.net.URI.create(job.peerUrl());
        java.net.URI url = base.resolve("/api/manifest/register");
        String body;
        try {
            body = mapper.writeValueAsString(manifest);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new RuntimeException("failed to serialize manifest for re-register", e);
        }
        java.net.http.HttpRequest req = java.net.http.HttpRequest.newBuilder(url)
            .header("Content-Type", "application/json")
            .header("X-NetCopy-Token", peerToken == null ? "" : peerToken)
            .timeout(java.time.Duration.ofSeconds(15))
            .POST(java.net.http.HttpRequest.BodyPublishers.ofString(body, java.nio.charset.StandardCharsets.UTF_8))
            .build();
        try (java.net.http.HttpClient client = java.net.http.HttpClient.newBuilder()
                .version(java.net.http.HttpClient.Version.HTTP_1_1)
                .connectTimeout(java.time.Duration.ofSeconds(10))
                .build()) {
            java.net.http.HttpResponse<String> r = client.send(req,
                java.net.http.HttpResponse.BodyHandlers.ofString());
            int s = r.statusCode();
            if (s >= 200 && s < 300) {
                log.info("job {} manifest re-registered with source ({}): HTTP {}",
                         job.id(), url, s);
            } else {
                log.warn("job {} manifest re-register returned HTTP {}: {}",
                         job.id(), s, r.body());
            }
        } catch (java.io.IOException ioe) {
            throw new RuntimeException("io error talking to source: " + ioe.getMessage(), ioe);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("interrupted while re-registering manifest", ie);
        }
    }

    /** Used by {@link TransferEngine} for {@code GET /api/transfers/{id}} status payloads. */
    record FileProgress(String fileId, String relPath, long size,
                        long bytesDone, String state, String hashHex,
                        long verifyBytesDone) {
        // Six-arg backward-compat constructor — older call sites assume verifyBytesDone == 0.
        FileProgress(String fileId, String relPath, long size,
                     long bytesDone, String state, String hashHex) {
            this(fileId, relPath, size, bytesDone, state, hashHex, 0L);
        }
    }

    private enum Outcome {
        COMPLETED, PAUSED, CANCELLED, FAILED
    }
}
