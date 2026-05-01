package dev.netcopy.transfer;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.netcopy.config.PathResolver;
import dev.netcopy.fs.ConflictPolicy;
import dev.netcopy.hash.HashCache;
import dev.netcopy.progress.ProgressBus;
import dev.netcopy.state.ChunkBitmap;
import dev.netcopy.state.FileSidecarStore;
import dev.netcopy.state.JobState;
import dev.netcopy.state.JobStore;
import dev.netcopy.state.SidecarStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Main orchestration entry point for in-bound transfers (we are the puller side).
 *
 * <p>Lifecycle of one transfer:
 * <ol>
 *   <li>{@link #start(NewTransferRequest)} persists a {@link JobState} (state {@link
 *       JobState.JobLifecycle#PLANNED}), instantiates a {@link Puller}, and submits it onto an
 *       internal virtual-thread executor.</li>
 *   <li>The puller transitions the job to {@link JobState.JobLifecycle#RUNNING} as soon as it
 *       starts pulling, drives every file/chunk in parallel via {@link Puller}, and on success
 *       transitions to {@link JobState.JobLifecycle#COMPLETED}. On failure the job is moved to
 *       {@link JobState.JobLifecycle#FAILED}.</li>
 *   <li>{@link #pause(String)} signals the puller to stop forking new work and persists state
 *       {@link JobState.JobLifecycle#PAUSED}; partial progress (sidecars) is kept on disk.</li>
 *   <li>{@link #resume(String)} re-creates a Puller for a previously paused/failed/planned job
 *       and starts it again. Already-finished chunks (recorded in the per-file bitmap) are
 *       skipped.</li>
 *   <li>{@link #cancel(String)} signals the puller to stop and persists state {@link
 *       JobState.JobLifecycle#CANCELLED}. Crucially this <strong>does not</strong> delete sidecar
 *       directories or partial files — the user can later resume the same job, or another job
 *       targeting the same path will reuse the partial.</li>
 * </ol>
 *
 * <p>This class is thread-safe: per-job mutations go through a {@link ConcurrentHashMap} and
 * follow a strict read-modify-write discipline against the persisted {@link JobStore}.
 */
public final class TransferEngine implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(TransferEngine.class);

    private final JobStore jobStore;
    private final SidecarStore sidecarStore;
    private final ProgressBus bus;
    private final PathResolver resolver;
    private final HashCache hashCache;

    /** Virtual-thread executor running per-job {@link Puller#run}. */
    private final ExecutorService jobExecutor;

    /** Active jobs tracked by id. Removed on terminal transitions (completed/failed/cancelled). */
    private final ConcurrentHashMap<String, JobHandle> handles = new ConcurrentHashMap<>();

    /** Reused JSON parser for deserialising persisted manifest strings. */
    private final ObjectMapper mapper;

    private volatile boolean closed;

    public TransferEngine(JobStore jobStore,
                          SidecarStore sidecarStore,
                          ProgressBus bus,
                          PathResolver resolver,
                          HashCache hashCache) {
        this.jobStore = Objects.requireNonNull(jobStore, "jobStore");
        this.sidecarStore = Objects.requireNonNull(sidecarStore, "sidecarStore");
        this.bus = Objects.requireNonNull(bus, "bus");
        this.resolver = Objects.requireNonNull(resolver, "resolver");
        this.hashCache = Objects.requireNonNull(hashCache, "hashCache");
        this.jobExecutor = Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual().name("netcopy-puller-", 0L).factory());
        this.mapper = new ObjectMapper()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            // Manifest's EntryType uses lowercase JSON tokens ("file" / "dir" / "symlink") via
            // @JsonValue. Jackson's default enum deserializer only matches the name, so we make
            // it case-insensitive to round-trip the serialized payload.
            .configure(com.fasterxml.jackson.databind.MapperFeature.ACCEPT_CASE_INSENSITIVE_ENUMS, true);
    }

    /** Test/back-door constructor that lets callers supply an externally-owned executor. */
    TransferEngine(JobStore jobStore,
                   SidecarStore sidecarStore,
                   ProgressBus bus,
                   PathResolver resolver,
                   HashCache hashCache,
                   ExecutorService jobExecutor) {
        this.jobStore = Objects.requireNonNull(jobStore, "jobStore");
        this.sidecarStore = Objects.requireNonNull(sidecarStore, "sidecarStore");
        this.bus = Objects.requireNonNull(bus, "bus");
        this.resolver = Objects.requireNonNull(resolver, "resolver");
        this.hashCache = Objects.requireNonNull(hashCache, "hashCache");
        this.jobExecutor = Objects.requireNonNull(jobExecutor, "jobExecutor");
        this.mapper = new ObjectMapper()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            // Manifest's EntryType uses lowercase JSON tokens ("file" / "dir" / "symlink") via
            // @JsonValue. Jackson's default enum deserializer only matches the name, so we make
            // it case-insensitive to round-trip the serialized payload.
            .configure(com.fasterxml.jackson.databind.MapperFeature.ACCEPT_CASE_INSENSITIVE_ENUMS, true);
    }

    // ---------------------------------------------------------------------------------------------
    // Public API
    // ---------------------------------------------------------------------------------------------

    /**
     * Starts a new transfer. Persists a fresh {@link JobState} (id auto-generated) and forks a
     * virtual thread that runs the {@link Puller}.
     *
     * @return the new job's id
     */
    public String start(NewTransferRequest req) {
        Objects.requireNonNull(req, "req");
        if (closed) {
            throw new IllegalStateException("TransferEngine is closed");
        }

        long now = System.currentTimeMillis();
        String id = UUID.randomUUID().toString();
        JobState job = new JobState(
            id,
            JobState.Direction.INBOUND,
            req.peerUrl(),
            req.peerTcpPort(),
            req.protocol(),
            req.manifestJson(),
            req.targetRootIdx(),
            req.targetSubdir(),
            req.conflictPolicy(),
            req.fileParallelism(),
            req.chunksPerFile(),
            JobState.JobLifecycle.PLANNED,
            now,
            now,
            null,
            null,
            null,
            JobState.CURRENT_SCHEMA_VERSION  // schemaVersion (v0.4.0+)
        );
        jobStore.create(job);
        log.info("engine.start: created job {} (protocol={}, peerUrl={}, tcpPort={})",
                 id, req.protocol(), req.peerUrl(), req.peerTcpPort());

        // Tell every wildcard-subscribed UI about the new transfer so they can populate the
        // card without round-tripping a /api/transfers snapshot. Manifest totals are extracted
        // best-effort from req.manifestJson() — failure here is informational only, the next
        // TransferProgress event will fill in the numbers anyway.
        long totalBytes = 0L;
        int totalFiles = 0;
        try {
            Manifest m = mapper.readValue(req.manifestJson(), Manifest.class);
            totalBytes = m.totalBytes();
            totalFiles = m.totalFiles();
        } catch (IOException ignored) { /* best-effort */ }
        bus.publish(new dev.netcopy.progress.ProgressEvent.TransferRegistered(
            id, now, "planned", protocolWireName(req.protocol()), req.peerUrl(),
            totalBytes, totalFiles));

        launch(job, req.peerToken());
        return id;
    }

    private static String protocolWireName(JobState.BlobProtocol p) {
        return switch (p) {
            case HTTP -> "http";
            case TCP -> "tcp";
        };
    }

    /**
     * Submits a previously-saved job for execution. Used both by {@link #start} (right after
     * persistence) and by {@link #resume} (to re-launch a paused/cancelled job).
     */
    private void launch(JobState job, String peerToken) {
        Puller puller = new Puller(
            job,
            peerToken,
            mapper,
            jobStore,
            sidecarStore,
            bus,
            resolver,
            hashCache);
        log.info("engine.launch: submitting puller for job {}", job.id());
        Future<?> future = jobExecutor.submit(() -> {
            try {
                puller.run();
            } catch (RuntimeException ex) {
                log.warn("puller for job {} threw: {}", job.id(), ex.toString(), ex);
                // Last-resort fallback: ensure the persisted job does not get stuck in RUNNING
                // when puller.run() leaks an unchecked exception past its own internal guards.
                // Without this, status() callers would poll forever expecting a terminal state.
                jobStore.load(job.id()).ifPresent(current -> {
                    if (current.state() == JobState.JobLifecycle.RUNNING
                        || current.state() == JobState.JobLifecycle.PLANNED) {
                        persistLifecycle(current, JobState.JobLifecycle.FAILED);
                    }
                });
            } finally {
                // Deregister so resume() can submit a fresh handle later.
                handles.remove(job.id());
            }
        });
        handles.put(job.id(), new JobHandle(puller, future, peerToken));
    }

    /** Pauses a running transfer. No-op if the job is already paused/terminal. */
    public void pause(String jobId) {
        Objects.requireNonNull(jobId, "jobId");
        JobHandle h = handles.get(jobId);
        if (h == null) {
            // Not currently running; if the persisted state is RUNNING (e.g. from a previous boot)
            // this gives users a way to clean up.
            jobStore.load(jobId).ifPresent(job -> {
                if (job.state() == JobState.JobLifecycle.RUNNING
                    || job.state() == JobState.JobLifecycle.PLANNED) {
                    persistLifecycle(job, JobState.JobLifecycle.PAUSED);
                }
            });
            return;
        }
        h.puller.requestPause();
    }

    /** Resumes a paused/cancelled/failed/planned job. No-op if already running. */
    public void resume(String jobId) {
        resume(jobId, null);
    }

    /**
     * Resume variant that accepts a fresh {@code peerToken} from the caller. The token is not
     * persisted in {@link JobState} for security reasons, so a JVM restart loses it; without
     * this overload, resuming any job that was paused by {@code docker stop} would always fail
     * with {@code 401 Unauthorized} from the source. The UI should pass its current peer token
     * here.
     *
     * <p>If {@code peerToken} is {@code null} or blank, the engine falls back to the in-memory
     * token from a still-live {@link JobHandle} (when resuming an active-but-paused job within
     * the same JVM); empty token after that means the puller will likely fail fast on the first
     * blob fetch.
     */
    public void resume(String jobId, String peerToken) {
        Objects.requireNonNull(jobId, "jobId");
        if (closed) {
            throw new IllegalStateException("TransferEngine is closed");
        }
        Optional<JobState> existing = jobStore.load(jobId);
        if (existing.isEmpty()) {
            return;
        }
        JobHandle h = handles.get(jobId);
        if (h != null && !h.future.isDone()) {
            // Already running.
            return;
        }
        JobState job = existing.get();
        if (job.state() == JobState.JobLifecycle.COMPLETED) {
            return;
        }
        // Prefer a freshly-supplied token, then the in-memory handle's token (same-JVM resume),
        // then empty (the puller will fail-fast on the source's auth check, which is the expected
        // signal for "user must re-enter the token").
        String token;
        if (peerToken != null && !peerToken.isBlank()) {
            token = peerToken;
        } else if (h != null) {
            token = h.peerToken;
        } else {
            token = "";
        }
        // Reset to RUNNING; the puller flips it again on its first iteration but the explicit flip
        // here is what the UI sees immediately after pressing the button.
        JobState restarted = withState(job, JobState.JobLifecycle.RUNNING);
        jobStore.save(restarted);
        launch(restarted, token);
    }

    /**
     * Cancels a running transfer. Sidecars and partial files are <strong>not</strong> deleted —
     * cancellation is a soft stop; the user can later resume the same job and pick up where this
     * one left off.
     */
    public void cancel(String jobId) {
        Objects.requireNonNull(jobId, "jobId");
        JobHandle h = handles.get(jobId);
        if (h == null) {
            jobStore.load(jobId).ifPresent(job -> {
                if (job.state() != JobState.JobLifecycle.COMPLETED) {
                    persistLifecycle(job, JobState.JobLifecycle.CANCELLED);
                }
            });
            return;
        }
        h.puller.requestCancel();
    }

    /**
     * Removes a terminal job from the persistent store so the UI can dismiss it permanently.
     *
     * <p>Only {@code COMPLETED} / {@code FAILED} / {@code CANCELLED} jobs may be dismissed —
     * attempting to dismiss a {@code RUNNING}, {@code PAUSED} or {@code PLANNED} job throws
     * {@link IllegalStateException} so the caller can map it to a 409 / 400 response. Sidecar
     * directories under the receive root are intentionally NOT touched: those belong to the
     * user and stay around for resume / forensic reasons.
     *
     * @return {@code true} if the job existed and was removed, {@code false} if no such id was
     *         in the store (idempotent — repeated calls quietly return false).
     * @throws IllegalStateException if the job is in a non-terminal lifecycle.
     */
    public boolean dismiss(String jobId) {
        Objects.requireNonNull(jobId, "jobId");
        Optional<JobState> opt = jobStore.load(jobId);
        if (opt.isEmpty()) {
            return false;
        }
        JobState job = opt.get();
        switch (job.state()) {
            case COMPLETED, FAILED, CANCELLED -> { /* terminal — fall through */ }
            default -> throw new IllegalStateException(
                "cannot dismiss non-terminal job " + jobId + " (state=" + job.state() + ")");
        }
        // Drop the in-memory handle if the puller already exited but the slot is still around.
        handles.remove(jobId);
        jobStore.delete(jobId);
        // Notify every wildcard-subscribed UI so the card disappears in tabs that didn't
        // initiate the dismiss themselves.
        bus.publish(new dev.netcopy.progress.ProgressEvent.TransferDismissed(
            jobId, System.currentTimeMillis()));
        return true;
    }

    /** Returns a status snapshot for {@code jobId} or {@link Optional#empty()} if unknown. */
    public Optional<TransferStatus> status(String jobId) {
        Objects.requireNonNull(jobId, "jobId");
        return jobStore.load(jobId).map(this::buildStatus);
    }

    /** Lists every persisted job, newest first. */
    public List<TransferStatus> listAll() {
        List<JobState> jobs = jobStore.listAll();
        List<TransferStatus> out = new ArrayList<>(jobs.size());
        for (JobState j : jobs) {
            out.add(buildStatus(j));
        }
        out.sort((a, b) -> Long.compare(b.createdAt(), a.createdAt()));
        return out;
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        // JVM-shutdown is NOT user-cancellation. Calling requestCancel() here would persist every
        // in-flight job as CANCELLED, which is terminal and surprises users who expect to docker
        // restart the container and pick up where they left off. Use requestPause() so the next
        // boot sees PAUSED and the UI's Resume button works as intended. Explicit user cancel
        // still goes through cancel(), which uses requestCancel() and persists CANCELLED.
        for (JobHandle h : handles.values()) {
            try {
                h.puller.requestPause();
            } catch (RuntimeException ignored) {
                // Best-effort.
            }
        }
        jobExecutor.shutdown();
        try {
            if (!jobExecutor.awaitTermination(10, TimeUnit.SECONDS)) {
                jobExecutor.shutdownNow();
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            jobExecutor.shutdownNow();
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Status snapshotting
    // ---------------------------------------------------------------------------------------------

    private TransferStatus buildStatus(JobState job) {
        // Snapshot of currently-active puller (if any) — gives us live throughput numbers.
        JobHandle h = handles.get(job.id());

        long currentBps = 0L;
        long avgBps = job.avgThroughputBps() != null ? job.avgThroughputBps() : 0L;
        long bytesDoneTotal = 0L;
        int filesDoneTotal = 0;
        Map<String, Puller.FileProgress> liveFiles = (h != null)
            ? h.puller.snapshotFileProgress()
            : Map.of();

        Manifest manifest;
        try {
            manifest = mapper.readValue(job.manifestJson(), Manifest.class);
        } catch (IOException e) {
            // Fall back to a stub status so the UI still renders the lifecycle.
            return new TransferStatus(
                job.id(), job.state(), job.protocol(),
                job.peerUrl(), 0L, 0L, 0, 0,
                currentBps, avgBps,
                job.createdAt(), job.totalDurationMs(),
                List.of(), null
            );
        }

        if (h != null) {
            currentBps = h.puller.currentThroughputBps();
            avgBps = h.puller.avgThroughputBps();
        }

        // Resolve the target base once per buildStatus so the per-file sidecar lookup below
        // doesn't repeat the work. Failures (rootIdx out of range, traversal-rejected subdir,
        // etc.) leave it null — we then skip the sidecar fallback entirely and the UI sees the
        // old 0-bytes behaviour, which is at least not wrong.
        Path targetBase = resolveTargetBaseQuietly(job);

        List<FileStatus> files = new ArrayList<>(manifest.entries().size());
        for (Manifest.Entry e : manifest.entries()) {
            if (e.type() != Manifest.EntryType.FILE) continue;
            Puller.FileProgress fp = liveFiles.get(e.id());
            String state = (fp != null) ? fp.state() : initialFileState(job);
            String hash = (fp != null) ? fp.hashHex() : null;
            long bytesDone;
            if (fp != null) {
                // Live puller is the source of truth — its fileProgress.bytesDone is updated
                // per-frame by the BlobPuller's bytesObserver, so this captures real-time work.
                bytesDone = fp.bytesDone();
            } else if ("done".equals(state) || "skipped".equals(state)) {
                bytesDone = e.size();
            } else {
                // No live handle — typical after a JVM restart on a paused/cancelled/failed job.
                // Reconstruct progress from the on-disk sidecar bitmap so the UI doesn't show 0/N
                // for transfers that already have most of the bytes saved. An absent sidecar
                // could mean (a) the file finished and was atomically renamed (final file is on
                // disk), or (b) the file never started. Distinguish via Files.exists on the
                // final target.
                bytesDone = readDoneBytesFromDisk(targetBase, e);
                if (bytesDone == e.size() && bytesDone > 0L) {
                    state = "done";
                }
            }
            files.add(new FileStatus(e.id(), e.relPath(), e.size(), bytesDone, state, hash));

            bytesDoneTotal += bytesDone;
            if ("done".equals(state) || "skipped".equals(state)) {
                filesDoneTotal += 1;
            }
        }

        // Per-job metrics snapshot — only available for jobs that have a live puller (the
        // ChunkMetrics lives on the Puller instance). Stopped/restarted jobs return null here
        // and the UI hides the per-job Performance tile accordingly.
        Map<String, Object> metrics = (h != null) ? h.puller.chunkMetrics().snapshot() : null;

        return new TransferStatus(
            job.id(), job.state(), job.protocol(),
            job.peerUrl(), manifest.totalBytes(), bytesDoneTotal,
            manifest.totalFiles(), filesDoneTotal,
            currentBps, avgBps,
            job.createdAt(), job.totalDurationMs(),
            List.copyOf(files),
            metrics
        );
    }

    private static String initialFileState(JobState job) {
        return switch (job.state()) {
            case COMPLETED -> "done";
            case CANCELLED, FAILED, PAUSED, PLANNED, RUNNING -> "pending";
        };
    }

    /**
     * Returns the {@code receiveRoots[targetRootIdx] / targetSubdir} base directory under which
     * the puller writes incoming files, or {@code null} if it can't be resolved (bad rootIdx,
     * traversal-rejected subdir, etc). Quiet helper used by status snapshots — failures here
     * mean we silently skip the sidecar-bitmap fallback rather than fail the whole snapshot.
     */
    private Path resolveTargetBaseQuietly(JobState job) {
        try {
            Path receiveRoot = resolver.receiveRoot(job.targetRootIdx());
            return (job.targetSubdir() == null || job.targetSubdir().isEmpty())
                ? receiveRoot
                : resolver.resolve(receiveRoot, job.targetSubdir());
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /**
     * Best-effort progress reconstruction from the on-disk sidecar bitmap, used for jobs whose
     * live puller is gone (paused / cancelled / failed jobs after a JVM restart). The bitmap
     * always reflects only chunks that have been fsynced AND verified, so summing the bits is
     * a correct lower bound on bytes already on disk.
     *
     * <p>Order of resolution:
     * <ol>
     *   <li>If the final file already exists at the target path, the previous run completed and
     *       atomically renamed — report 100%.</li>
     *   <li>Else if the sidecar's {@code chunks.bitmap} is readable, sum the byte lengths of
     *       chunks whose bit is set.</li>
     *   <li>Else 0 (file never started).</li>
     * </ol>
     *
     * <p>Returns 0 on any I/O failure rather than throwing — a status snapshot must never crash.
     */
    private static long readDoneBytesFromDisk(Path targetBase, Manifest.Entry e) {
        if (targetBase == null) return 0L;
        Path targetAbs;
        try {
            targetAbs = targetBase.resolve(e.relPath()).normalize();
        } catch (RuntimeException ex) {
            return 0L;
        }
        if (Files.exists(targetAbs) && Files.isRegularFile(targetAbs)) {
            // Final file is on disk — sidecar is gone (cleaned up after rename).
            return e.size();
        }
        Path bitmapFile = targetAbs.resolveSibling(targetAbs.getFileName().toString() + ".netcopy")
                                   .resolve("chunks.bitmap");
        if (!Files.isRegularFile(bitmapFile)) {
            return 0L;
        }
        try {
            // ChunkBitmap.load reads the file inside try-with-resources and returns a bitmap
            // whose backing channel is unopened — we only call get() below, never flush(), so
            // there's no channel to close on this path.
            ChunkBitmap bm = ChunkBitmap.load(bitmapFile, e.chunks().size());
            long sum = 0L;
            for (SidecarStore.Chunk c : e.chunks()) {
                if (bm.get(c.idx())) {
                    sum += c.len();
                }
            }
            return Math.min(sum, e.size());
        } catch (RuntimeException ignored) {
            // Malformed bitmap, mismatched chunk count, etc. — fall back to "no progress".
            return 0L;
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Job state helpers
    // ---------------------------------------------------------------------------------------------

    private void persistLifecycle(JobState job, JobState.JobLifecycle target) {
        try {
            jobStore.save(withState(job, target));
        } catch (UncheckedIOException ex) {
            log.warn("failed to persist lifecycle {} for job {}: {}",
                target, job.id(), ex.toString());
        }
    }

    private static JobState withState(JobState job, JobState.JobLifecycle state) {
        long now = System.currentTimeMillis();
        // NB: spelled out as an if/else (rather than a ternary) because a ternary mixing a
        // primitive `long` with a boxed `Long` triggers JLS §15.25.2 numeric promotion, which
        // unboxes the `Long` operand. When `job.completedAt()` is null (the normal case for any
        // non-COMPLETED transition), that auto-unboxing throws NullPointerException — which is
        // exactly what left the fallback in launch() unable to mark jobs FAILED.
        Long completedAt;
        if (state == JobState.JobLifecycle.COMPLETED) {
            completedAt = now;
        } else {
            completedAt = job.completedAt();
        }
        return new JobState(
            job.id(), job.direction(), job.peerUrl(), job.peerTcpPort(), job.protocol(),
            job.manifestJson(), job.targetRootIdx(), job.targetSubdir(),
            job.conflictPolicy(), job.fileParallelism(), job.chunksPerFile(),
            state,
            job.createdAt(), now, completedAt,
            job.totalDurationMs(), job.avgThroughputBps(),
            JobState.CURRENT_SCHEMA_VERSION  // schemaVersion (v0.4.0+)
        );
    }

    // ---------------------------------------------------------------------------------------------
    // Records: input + status
    // ---------------------------------------------------------------------------------------------

    /** Input passed by {@link dev.netcopy.server.TransferRoutes} into {@link #start(NewTransferRequest)}. */
    public record NewTransferRequest(
        String peerUrl,
        int peerTcpPort,
        String peerToken,
        JobState.BlobProtocol protocol,
        String manifestJson,
        int targetRootIdx,
        String targetSubdir,
        ConflictPolicy conflictPolicy,
        int fileParallelism,
        int chunksPerFile
    ) {
        public NewTransferRequest {
            Objects.requireNonNull(peerUrl, "peerUrl");
            Objects.requireNonNull(peerToken, "peerToken");
            Objects.requireNonNull(protocol, "protocol");
            Objects.requireNonNull(manifestJson, "manifestJson");
            Objects.requireNonNull(conflictPolicy, "conflictPolicy");
            if (targetRootIdx < 0) {
                throw new IllegalArgumentException("targetRootIdx must be >= 0");
            }
            if (fileParallelism < 1) {
                throw new IllegalArgumentException("fileParallelism must be >= 1");
            }
            if (chunksPerFile < 1) {
                throw new IllegalArgumentException("chunksPerFile must be >= 1");
            }
        }
    }

    /** Status snapshot returned by {@link #status} and {@link #listAll}. */
    public record TransferStatus(
        String id,
        JobState.JobLifecycle state,
        JobState.BlobProtocol protocol,
        String peerUrl,
        long totalBytes,
        long bytesDone,
        int totalFiles,
        int filesDone,
        long currentThroughputBps,
        long avgThroughputBps,
        long createdAt,
        Long totalDurationMs,
        List<FileStatus> files,
        /** Per-job timing snapshot (source latency / wire / fsync stats) — {@code null} for
         *  jobs whose live puller is gone. See {@link dev.netcopy.metrics.ChunkMetrics}. */
        Map<String, Object> metrics
    ) {}

    /**
     * Per-file row in {@link TransferStatus#files()}.
     *
     * @param state    one of {@code pending}/{@code downloading}/{@code verifying}/{@code done}
     *                 /{@code failed}/{@code skipped}.
     * @param hashHex  lower-case hex of the file's xxh3-128 once finalized; {@code null} otherwise.
     */
    public record FileStatus(
        String id,
        String relPath,
        long size,
        long bytesDone,
        String state,
        String hashHex
    ) {}

    /**
     * Internal handle: a running puller plus the {@link Future} representing its execution and
     * the peer token (kept in memory only — never persisted).
     */
    private record JobHandle(Puller puller, Future<?> future, String peerToken) {
        JobHandle {
            Objects.requireNonNull(puller, "puller");
            Objects.requireNonNull(future, "future");
            Objects.requireNonNull(peerToken, "peerToken");
        }
    }

    /**
     * Convenience factory used by {@link dev.netcopy.App} to wire the production
     * {@link FileSidecarStore} when no custom store is required.
     */
    public static TransferEngine withDefaultSidecarStore(JobStore jobStore,
                                                         ProgressBus bus,
                                                         PathResolver resolver,
                                                         HashCache hashCache) {
        return new TransferEngine(jobStore, new FileSidecarStore(), bus, resolver, hashCache);
    }
}
