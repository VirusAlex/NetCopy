package dev.netcopy.transfer;

import java.io.IOException;
import java.util.List;
import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import dev.netcopy.hash.HashMismatchException;
import dev.netcopy.progress.ProgressBus;
import dev.netcopy.progress.ProgressEvent;
import dev.netcopy.state.Sidecar;
import dev.netcopy.state.SidecarStore;
import dev.netcopy.state.SidecarStore.Chunk;

/**
 * Pulls a single chunk of a single file via a {@link BlobPuller} and persists it.
 *
 * <p>One {@link #execute} call is the smallest unit of progress in a NetCopy transfer:
 * <ol>
 *   <li>Look up the chunk plan entry for {@code chunkIdx}.</li>
 *   <li>Call {@link BlobPuller#pullChunk} which streams bytes into the sidecar's partial channel
 *       at the chunk's absolute offset.</li>
 *   <li>Mark the chunk done in the sidecar (this fsyncs the partial range and persists the
 *       bitmap inside {@link SidecarStore#markChunkDone}).</li>
 *   <li>Record the bytes in the {@link ThroughputMeter}.</li>
 *   <li>Publish a {@link ProgressEvent.ChunkCompleted} on the {@link ProgressBus}.</li>
 * </ol>
 *
 * <p><b>Retry policy.</b> {@link IOException} and {@link HashMismatchException} from the puller
 * are retried up to {@code 3} times total (i.e. up to two retries after the first failure) with
 * a fixed backoff schedule of {@code 200 ms} before retry #2 and {@code 1000 ms} before retry #3.
 * The trailing {@code 5000 ms} step in the contract is reserved for the next layer (per-file or
 * per-job back-off) and is documented here so the schedule is greppable. If the third attempt
 * also fails, the most recent exception is propagated so the caller (the per-file Puller in T4.1)
 * can mark the chunk failed and decide how to escalate.
 *
 * <p>This class is stateless beyond its constructor inputs and is safe to invoke concurrently
 * for different {@code (fileId, chunkIdx)} pairs. The underlying {@link java.nio.channels.FileChannel}
 * supports positional writes from multiple threads, and {@link SidecarStore#markChunkDone} is
 * synchronised internally via the sidecar's bitmap.
 */
public final class ChunkWorker {

    private static final Logger log = LoggerFactory.getLogger(ChunkWorker.class);

    /** Maximum attempts (initial try + retries). */
    static final int MAX_ATTEMPTS = 3;
    /** Backoff schedule: sleep before attempt N+1 = BACKOFF_MS[N] (only first {@code MAX_ATTEMPTS-1} entries used). */
    static final long[] BACKOFF_MS = {200L, 1000L, 5000L};

    private final BlobPuller puller;
    private final SidecarStore sidecarStore;
    private final ProgressBus bus;
    private final ThroughputMeter meter;
    private final String transferId;
    private final String manifestId;

    public ChunkWorker(BlobPuller puller,
                       SidecarStore sidecarStore,
                       ProgressBus bus,
                       ThroughputMeter meter,
                       String transferId,
                       String manifestId) {
        this.puller = Objects.requireNonNull(puller, "puller");
        this.sidecarStore = Objects.requireNonNull(sidecarStore, "sidecarStore");
        this.bus = Objects.requireNonNull(bus, "bus");
        this.meter = Objects.requireNonNull(meter, "meter");
        this.transferId = Objects.requireNonNull(transferId, "transferId");
        this.manifestId = Objects.requireNonNull(manifestId, "manifestId");
    }

    /**
     * Pulls and persists chunk {@code chunkIdx} of {@code fileId}, retrying transient failures
     * up to {@link #MAX_ATTEMPTS} times. On success the chunk is fsynced, marked in the bitmap,
     * accounted for in the throughput meter and a {@link ProgressEvent.ChunkCompleted} event is
     * published.
     *
     * @throws IOException          if the puller failed all attempts with an {@link IOException}
     * @throws HashMismatchException if the puller failed all attempts with a hash mismatch
     * @throws InterruptedException if the calling thread was interrupted during a backoff sleep
     */
    public void execute(Sidecar s, String fileId, int chunkIdx) throws IOException, InterruptedException {
        Objects.requireNonNull(s, "sidecar");
        Objects.requireNonNull(fileId, "fileId");

        Chunk chunk = findChunk(s.meta().plan(), chunkIdx);

        Throwable lastFailure = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                byte[] hash = puller.pullChunk(
                    manifestId, fileId, chunk.offset(), chunk.len(), s.channel());
                sidecarStore.markChunkDone(s, chunkIdx, hash);
                // Throughput is now metered live by the BlobPuller's bytes-observer
                // (see Puller#createBlobPuller). We used to call meter.onBytes(chunk.len())
                // once here on success, which made currentBps spike to 32-64 MB/s every
                // ~40 s and read 0 the rest of the time — fine for avg, useless for the UI.
                bus.publish(new ProgressEvent.ChunkCompleted(
                    transferId,
                    System.currentTimeMillis(),
                    fileId,
                    chunkIdx,
                    chunk.len()));
                return;
            } catch (HashMismatchException | IOException e) {
                lastFailure = e;
                log.warn("chunk pull failed (attempt {}/{}) fileId={} chunkIdx={} offset={} len={}: {}",
                    attempt, MAX_ATTEMPTS, fileId, chunkIdx, chunk.offset(), chunk.len(),
                    e.toString());
                if (attempt < MAX_ATTEMPTS) {
                    Thread.sleep(BACKOFF_MS[attempt - 1]);
                }
            }
        }

        // All attempts exhausted: propagate the most recent failure preserving its type.
        if (lastFailure instanceof IOException io) {
            throw io;
        }
        if (lastFailure instanceof HashMismatchException hm) {
            throw hm;
        }
        // Should never happen — the loop only assigns IOException / HashMismatchException to
        // lastFailure, and a successful attempt returns directly.
        throw new IllegalStateException(
            "ChunkWorker exhausted retries with unexpected failure type", lastFailure);
    }

    private static Chunk findChunk(List<Chunk> plan, int chunkIdx) {
        for (Chunk c : plan) {
            if (c.idx() == chunkIdx) {
                return c;
            }
        }
        throw new IndexOutOfBoundsException(
            "chunkIdx " + chunkIdx + " not present in plan of size " + plan.size());
    }
}
