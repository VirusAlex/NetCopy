package dev.netcopy.metrics;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Source-side per-{@code REQUEST} timing accumulator. The TCP server's
 * {@code TcpConnectionHandler} feeds, for each request it serves:
 *
 * <ul>
 *   <li>{@code hash_time}  — first pass through the byte range to compute the XXH3-128
 *       digest broadcast in the {@code DATA_HEAD} frame.</li>
 *   <li>{@code read_time}  — wall time spent in {@code FileChannel.read} during the
 *       {@code streamRange} second pass (disk-bound work).</li>
 *   <li>{@code write_time} — wall time spent in {@code SocketChannel.write} during
 *       {@code streamRange} (network-bound, including TCP backpressure waits).</li>
 * </ul>
 *
 * <p>Splitting read vs write lets us tell "source is disk-limited" from "source is
 * network-limited" without guessing — if {@code write_time.p95} is large while
 * {@code read_time.p95} is small, the receiver's fsync queue (or LAN saturation) is
 * back-pressuring us; if it's the other way around, the source HDD is the bottleneck.
 *
 * <p>One singleton per source-side server. Counters are cumulative since process start.
 */
public final class ServeMetrics {

    private final DurationStats hashTime = new DurationStats();
    private final DurationStats readTime = new DurationStats();
    private final DurationStats writeTime = new DurationStats();

    private final AtomicLong requestsServed = new AtomicLong();
    private final AtomicLong bytesServed    = new AtomicLong();
    private final AtomicLong inFlight       = new AtomicLong();
    private final AtomicLong errors         = new AtomicLong();

    public void recordRequest(long hashNanos,
                              long readNanos,
                              long writeNanos,
                              long bytes) {
        if (hashNanos > 0)  hashTime.record(hashNanos);
        if (readNanos > 0)  readTime.record(readNanos);
        if (writeNanos > 0) writeTime.record(writeNanos);
        requestsServed.incrementAndGet();
        bytesServed.addAndGet(bytes);
    }

    public void incError()         { errors.incrementAndGet(); }
    public void enterInFlight()    { inFlight.incrementAndGet(); }
    public void exitInFlight()     { inFlight.decrementAndGet(); }

    public Map<String, Object> snapshot() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("requestsServed", requestsServed.get());
        out.put("bytesServed",    bytesServed.get());
        out.put("inFlight",       inFlight.get());
        out.put("errors",         errors.get());
        out.put("hashTime",  hashTime.snapshot());
        out.put("readTime",  readTime.snapshot());
        out.put("writeTime", writeTime.snapshot());
        return out;
    }
}
