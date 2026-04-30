package dev.netcopy.metrics;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Per-{@link dev.netcopy.transfer.Puller Puller} chunk-level timing accumulator. The receiver's
 * {@code ChunkWorker} feeds three timestamps per pulled chunk:
 *
 * <ul>
 *   <li>{@code t_request}     — just before sending the {@code REQUEST} frame</li>
 *   <li>{@code t_first_byte}  — first inbound {@code DATA} frame body received</li>
 *   <li>{@code t_last_byte}   — {@code DATA_END} processed (all bytes verified)</li>
 *   <li>{@code t_persisted}   — after {@code SidecarStore.markChunkDone} returns
 *                                (fsync of partial + bitmap completed)</li>
 * </ul>
 *
 * <p>From which we derive:
 * <ul>
 *   <li>{@code source_latency = t_first_byte - t_request} — time the source spent before
 *       the first byte appeared on our wire (its {@code hashRange()} pre-pass + scheduling).</li>
 *   <li>{@code wire_time = t_last_byte - t_first_byte} — actual byte-transfer time;
 *       {@code chunkBytes / wire_time} is the closest thing we have to true wire bandwidth.</li>
 *   <li>{@code persist_time = t_persisted - t_last_byte} — receiver-side fsync overhead.</li>
 * </ul>
 *
 * <p>Plus pool-acquire wait time, attempted/succeeded/retried/failed counters, and total
 * useful bytes pulled (excluding bytes from failed-then-retried attempts).
 *
 * <p>All three duration breakdowns let us answer "where does our 12 MB/s go" precisely:
 * if {@code source_latency.p95} dominates, the source is the bottleneck (its hash pre-pass
 * or disk read); if {@code persist_time.p95} dominates, our fsync on ZFS is the bottleneck;
 * if {@code wire_time / bytes} times out at the gigabit limit, neither side is at fault.
 */
public final class ChunkMetrics {

    private final DurationStats sourceLatency = new DurationStats();
    private final DurationStats wireTime = new DurationStats();
    private final DurationStats persistTime = new DurationStats();
    private final DurationStats poolAcquireWait = new DurationStats();

    private final AtomicLong attempts   = new AtomicLong();
    private final AtomicLong succeeded  = new AtomicLong();
    private final AtomicLong retried    = new AtomicLong();
    private final AtomicLong failed     = new AtomicLong();
    private final AtomicLong inFlight   = new AtomicLong();
    private final AtomicLong bytesPulled = new AtomicLong();

    /** Records one fully-attempted-then-succeeded pull. {@code firstByteNanos} may be 0 to
     *  signal "no first-byte fence available" (HTTP path before instrumentation, mostly). */
    public void recordSuccess(long requestNanos,
                              long firstByteNanos,
                              long lastByteNanos,
                              long persistedNanos,
                              long chunkBytes) {
        if (firstByteNanos > requestNanos) {
            sourceLatency.record(firstByteNanos - requestNanos);
        }
        if (lastByteNanos > firstByteNanos && firstByteNanos > 0) {
            wireTime.record(lastByteNanos - firstByteNanos);
        }
        if (persistedNanos > lastByteNanos) {
            persistTime.record(persistedNanos - lastByteNanos);
        }
        succeeded.incrementAndGet();
        bytesPulled.addAndGet(chunkBytes);
    }

    public void recordPoolAcquireWait(long nanos)  { poolAcquireWait.record(nanos); }
    public void incAttempts()                      { attempts.incrementAndGet(); }
    public void incRetried()                       { retried.incrementAndGet(); }
    public void incFailed()                        { failed.incrementAndGet(); }
    public void enterInFlight()                    { inFlight.incrementAndGet(); }
    public void exitInFlight()                     { inFlight.decrementAndGet(); }

    /**
     * JSON-friendly snapshot keyed under the matching {@code TransferStatus.metrics} field.
     * {@link DurationStats#snapshot()} uses ms as the time unit.
     */
    public Map<String, Object> snapshot() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("attempts",   attempts.get());
        out.put("succeeded",  succeeded.get());
        out.put("retried",    retried.get());
        out.put("failed",     failed.get());
        out.put("inFlight",   inFlight.get());
        out.put("bytesPulled", bytesPulled.get());
        out.put("sourceLatency", sourceLatency.snapshot());
        out.put("wireTime",      wireTime.snapshot());
        out.put("persistTime",   persistTime.snapshot());
        out.put("poolAcquireWait", poolAcquireWait.snapshot());
        return out;
    }
}
