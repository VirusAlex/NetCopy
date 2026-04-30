package dev.netcopy.transfer;

import java.io.IOException;
import java.nio.channels.FileChannel;

import dev.netcopy.hash.HashMismatchException;

/**
 * Pulls a contiguous byte range of a file from a peer and writes it directly into the local
 * sidecar's {@code data.partial} channel.
 *
 * <p>The two production implementations are {@link HttpBlobPuller} (HTTP/1.1 with {@code Range:}
 * requests) and {@link TcpBlobPuller} (binary frames over a long-lived TCP connection pool).
 * The interface is intentionally <strong>not sealed</strong> so unit tests can supply
 * lightweight in-memory implementations without going through the wire transport.
 *
 * <p>{@link #pullChunk} writes received bytes via positional
 * {@link FileChannel#write(java.nio.ByteBuffer, long) partialChannel.write(buf, offset+written)}
 * &mdash; the channel's internal position is never used, which is what lets multiple workers
 * write into the same partial concurrently as long as their byte ranges do not overlap.
 *
 * <p>While bytes flow in, the implementation also feeds them through an xxh3-128 hasher and
 * returns the final digest from {@link #pullChunk}. If the peer advertised an authoritative
 * per-chunk hash (e.g. via the HTTP {@code X-Chunk-Hash} header or the TCP {@code DataHead}
 * frame) and the computed digest does not match it, implementations must throw
 * {@link HashMismatchException} so the caller can retry.
 */
public interface BlobPuller extends AutoCloseable {

    /**
     * Pulls bytes {@code [offset, offset+length)} of {@code (manifestId, fileId)} from the peer
     * and writes them into {@code partialChannel} at the same absolute offset using positional
     * writes. Returns the xxh3-128 digest (16 bytes) of the bytes that were received.
     *
     * <p>{@code onFirstByte} is invoked exactly once per call, the first time the implementation
     * has byte-level evidence that the source has begun streaming (the first inbound DATA frame
     * for TCP, the first non-zero {@code InputStream.read} for HTTP). It exists so
     * {@link ChunkWorker} can split "time the source spent before sending anything" from
     * "time the bytes spent on the wire" for the per-chunk metrics. Call sites that don't care
     * pass {@code () -> {}}.
     *
     * @throws HashMismatchException if the peer announced a per-chunk hash and the received
     *                               bytes did not hash to that value
     * @throws IOException           on transport errors, short reads, etc.
     */
    byte[] pullChunk(String manifestId, String fileId,
                     long offset, long length,
                     FileChannel partialChannel,
                     Runnable onFirstByte) throws IOException;

    /** Closes any owned transport resources (HTTP client, TCP sockets, ...). Idempotent. */
    void close();

    /**
     * Most-recently observed wait time inside the puller's connection pool / client (nanos).
     * For HTTP this is essentially 0 — {@code java.net.http.HttpClient}'s pool is internal and
     * we don't see contention from outside. For TCP it's the time {@code TcpConnectionPool.acquire}
     * spent blocking on a free slot, which surfaces when the receiver's chunk parallelism is
     * higher than the open-socket budget. Read by {@link ChunkWorker} right after a successful
     * {@link #pullChunk} so the wait time can be attributed to the chunk that incurred it.
     */
    default long lastPoolAcquireWaitNanos() { return 0L; }
}
