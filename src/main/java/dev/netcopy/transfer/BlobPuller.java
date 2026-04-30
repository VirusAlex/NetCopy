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
     * @throws HashMismatchException if the peer announced a per-chunk hash and the received
     *                               bytes did not hash to that value
     * @throws IOException           on transport errors, short reads, etc.
     */
    byte[] pullChunk(String manifestId, String fileId,
                     long offset, long length,
                     FileChannel partialChannel) throws IOException;

    /** Closes any owned transport resources (HTTP client, TCP sockets, ...). Idempotent. */
    void close();
}
