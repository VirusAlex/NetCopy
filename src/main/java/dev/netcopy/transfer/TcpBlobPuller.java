package dev.netcopy.transfer;

import dev.netcopy.hash.ChunkVerifier;
import dev.netcopy.hash.HashMismatchException;
import dev.netcopy.hash.Hasher;
import dev.netcopy.hash.Xxh3Hasher;
import dev.netcopy.server.tcp.Frame;
import dev.netcopy.server.tcp.FrameCodec;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.SocketChannel;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.BiConsumer;

/**
 * TCP-flavoured {@link BlobPuller}. Maintains a {@link TcpConnectionPool} of long-lived sockets
 * to the peer's data port; each {@link #pullChunk} leases one connection, drives a
 * {@link Frame.Request} → {@link Frame.DataHead} → N × {@link Frame.Data} → {@link Frame.DataEnd}
 * exchange, then returns the connection to the pool.
 *
 * <p>While bytes flow in they are written into {@code partialChannel} via positional
 * {@link FileChannel#write(ByteBuffer, long)} (so multiple workers can share one partial channel
 * without serializing on its position) and simultaneously fed to a streaming {@link Xxh3Hasher}.
 * The peer-supplied {@code DataHead.xxh3} is then verified against the locally computed digest;
 * a mismatch raises {@link HashMismatchException} and propagates to {@link ChunkWorker}'s retry
 * loop.
 *
 * <p>Failure handling — every distinct outcome maps to a specific exception type so callers can
 * pattern-match without parsing free-form messages:
 * <ul>
 *   <li>{@link FrameCodec#ERR_NOT_FOUND} → {@link BlobNotFoundException} (job-level fatal).</li>
 *   <li>{@link FrameCodec#ERR_BAD_REQUEST} / {@link FrameCodec#ERR_INTERNAL} / others →
 *       {@link IOException} with a descriptive message; the connection is discarded.</li>
 *   <li>{@link IOException} during the I/O loop → {@link IOException}; connection discarded so
 *       the next acquire opens a fresh socket.</li>
 *   <li>{@link HashMismatchException} → connection discarded so a retried pull does not reuse a
 *       socket that may have a desynchronised stream.</li>
 * </ul>
 *
 * <p>Reconnect/retry policy is intentionally <em>not</em> implemented here — {@link ChunkWorker}
 * owns the backoff loop. This class's contract is "one shot per call: succeed or throw".
 */
public final class TcpBlobPuller implements BlobPuller, AutoCloseable {

    /** Observer that does nothing — used when callers don't supply one (tests, defaults). */
    private static final BiConsumer<String, Long> NO_OP_OBSERVER = (fileId, delta) -> { };

    private final TcpConnectionPool pool;

    /**
     * Receives every batch of bytes as it arrives off the wire, BEFORE the chunk is verified or
     * committed. The first arg is the {@code fileId} from {@link #pullChunk}; the second is the
     * size of the {@link Frame.Data} frame's payload in bytes. Called once per inbound DATA
     * frame, on whichever thread is driving {@link #pullChunk}. Implementations must be cheap
     * and exception-safe.
     *
     * <p>Used by the {@link Puller}-side wiring to feed the live throughput meter and the
     * per-file {@code bytesDone} counter as bytes flow, instead of in chunky bursts at
     * {@link ChunkWorker} completion. This is what makes the UI's "current throughput"
     * non-zero and the progress bar move during the first chunk's lifetime.
     *
     * <p>NOTE on retries: on transport / hash failures, the {@link ChunkWorker} re-pulls the
     * same byte range; the observer will be invoked twice for the failed-then-succeeded bytes,
     * so a downstream {@code fileProgress.bytesDone} accumulator may overshoot the file size.
     * Callers that care should clamp.
     */
    private final BiConsumer<String, Long> bytesObserver;

    /**
     * @param peerHost     hostname or IPv4/IPv6 literal of the peer's blob-data endpoint
     * @param peerTcpPort  TCP port (separate from the peer's HTTP/REST port)
     * @param token        shared secret token; sent in every {@link Frame.Hello}
     * @param poolSize     maximum number of live connections; chosen by the caller to match the
     *                     job's {@code chunksPerFile} parallelism
     */
    public TcpBlobPuller(String peerHost, int peerTcpPort, String token, int poolSize) {
        this(peerHost, peerTcpPort, token, poolSize, NO_OP_OBSERVER);
    }

    /**
     * Variant that wires up a per-frame {@code bytesObserver}. See {@link #bytesObserver} for
     * the contract.
     */
    public TcpBlobPuller(String peerHost, int peerTcpPort, String token, int poolSize,
                         BiConsumer<String, Long> bytesObserver) {
        this.pool = new TcpConnectionPool(peerHost, peerTcpPort, token, poolSize);
        this.bytesObserver = bytesObserver != null ? bytesObserver : NO_OP_OBSERVER;
    }

    @Override
    public byte[] pullChunk(String manifestId, String fileId, long offset, long length,
                            FileChannel partialChannel, Runnable onFirstByte) throws IOException {
        if (manifestId == null) {
            throw new IllegalArgumentException("manifestId must not be null");
        }
        if (fileId == null) {
            throw new IllegalArgumentException("fileId must not be null");
        }
        if (offset < 0L) {
            throw new IllegalArgumentException("offset must be >= 0, got " + offset);
        }
        if (length < 0L) {
            throw new IllegalArgumentException("length must be >= 0, got " + length);
        }
        if (partialChannel == null) {
            throw new IllegalArgumentException("partialChannel must not be null");
        }

        UUID manifestUuid;
        try {
            manifestUuid = UUID.fromString(manifestId);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("manifestId is not a valid UUID: " + manifestId, e);
        }

        SocketChannel sc = pool.acquire();
        boolean keepConnection = false;
        try {
            int reqId = ThreadLocalRandom.current().nextInt();
            FrameCodec.write(sc, new Frame.Request(reqId, manifestUuid, fileId, offset, length));

            Frame first = readNext(sc);
            Frame.DataHead head = switch (first) {
                case Frame.DataHead h -> h;
                case Frame.Err err -> {
                    throwForErr(err);
                    yield null; // unreachable — throwForErr always throws.
                }
                default -> throw new IOException(
                    "expected DATA_HEAD, got " + first.getClass().getSimpleName());
            };
            if (head.reqId() != reqId) {
                throw new IOException(
                    "DATA_HEAD reqId mismatch: expected=" + reqId + " got=" + head.reqId());
            }
            if (head.length() != length) {
                throw new IOException(
                    "DATA_HEAD length mismatch: expected=" + length + " got=" + head.length());
            }
            // v1: head.xxh3 is the authoritative hash, verified against locally-computed
            //     digest at end-of-stream.
            // v2: head.xxh3 is sentinel zeros (source single-passed and couldn't put the
            //     real hash up front); the real hash arrives in the trailing DataEndV2.
            byte negotiatedVer = pool.protoVerOf(sc);
            byte[] headHash = head.xxh3();

            Hasher hasher = new Xxh3Hasher();
            long received = 0L;
            boolean firstByteSeen = false;
            while (true) {
                Frame next = readNext(sc);
                if (next instanceof Frame.Data data) {
                    if (data.reqId() != reqId) {
                        throw new IOException(
                            "DATA reqId mismatch: expected=" + reqId + " got=" + data.reqId());
                    }
                    byte[] body = data.bytes();
                    if (!firstByteSeen && body.length > 0) {
                        firstByteSeen = true;
                        // Fire the first-byte fence BEFORE writing/hashing so the metric
                        // captures pure source-side latency (between our REQUEST and the
                        // first DATA frame off the wire), not our own per-frame work.
                        if (onFirstByte != null) {
                            try { onFirstByte.run(); } catch (RuntimeException ignored) { /* swallow */ }
                        }
                    }
                    if (body.length == 0) {
                        continue;
                    }
                    if (received + body.length > length) {
                        throw new IOException(
                            "DATA frames exceeded announced length: announced=" + length
                                + " received=" + (received + body.length));
                    }
                    writeAt(partialChannel, ByteBuffer.wrap(body), offset + received);
                    hasher.update(body, 0, body.length);
                    received += body.length;
                    // Live progress signal — fed BEFORE we commit the chunk so the UI's
                    // throughput meter and per-file bytesDone update mid-chunk instead of
                    // in 32 MB bursts every ~40 s.
                    try {
                        bytesObserver.accept(fileId, (long) body.length);
                    } catch (RuntimeException ignored) {
                        // Observer must not break the puller; swallow.
                    }
                } else if (next instanceof Frame.DataEnd end) {
                    if (negotiatedVer >= 2) {
                        throw new IOException(
                            "got v1 DATA_END on v2-negotiated connection (source bug?)");
                    }
                    if (end.reqId() != reqId) {
                        throw new IOException(
                            "DATA_END reqId mismatch: expected=" + reqId + " got=" + end.reqId());
                    }
                    break;
                } else if (next instanceof Frame.DataEndV2 endV2) {
                    if (negotiatedVer < 2) {
                        throw new IOException(
                            "got v2 DATA_END_V2 on v1-negotiated connection (source bug?)");
                    }
                    if (endV2.reqId() != reqId) {
                        throw new IOException(
                            "DATA_END_V2 reqId mismatch: expected=" + reqId + " got=" + endV2.reqId());
                    }
                    // v2's trailer carries the authoritative hash. Replace the sentinel from
                    // DataHead so the verify call below compares against this one.
                    headHash = endV2.xxh3();
                    break;
                } else if (next instanceof Frame.Err err) {
                    throwForErr(err);
                    // unreachable — throwForErr always throws; this throw satisfies the compiler.
                    throw new IOException("unreachable");
                } else {
                    throw new IOException(
                        "unexpected frame mid-stream: " + next.getClass().getSimpleName());
                }
            }
            if (received != length) {
                throw new IOException(
                    "short stream: announced=" + length + " received=" + received);
            }

            byte[] actualHash = hasher.digest();
            ChunkVerifier.verify(headHash, actualHash);

            keepConnection = true;
            return actualHash;
        } finally {
            if (keepConnection) {
                pool.release(sc);
            } else {
                pool.discard(sc);
            }
        }
    }

    @Override
    public void close() {
        pool.close();
    }

    @Override
    public long lastPoolAcquireWaitNanos() {
        return pool.lastAcquireWaitNanos();
    }

    // --------------------------------------------------------------------------------------------

    private static Frame readNext(SocketChannel sc) throws IOException {
        Frame frame = FrameCodec.read(sc);
        if (frame == null) {
            throw new IOException("peer closed connection mid-stream");
        }
        return frame;
    }

    /**
     * Always throws — either {@link BlobNotFoundException} ({@link FrameCodec#ERR_NOT_FOUND}) or
     * {@link IOException} for every other peer-reported error code.
     */
    private static void throwForErr(Frame.Err err) throws IOException {
        switch (err.code()) {
            case FrameCodec.ERR_NOT_FOUND ->
                throw new BlobNotFoundException(
                    "peer reports blob not found: " + err.message());
            case FrameCodec.ERR_BAD_REQUEST ->
                throw new IOException("bad request: " + err.message());
            case FrameCodec.ERR_INTERNAL ->
                throw new IOException("server internal: " + err.message());
            case FrameCodec.ERR_UNAUTHORIZED ->
                throw new IOException("unauthorized: " + err.message());
            case FrameCodec.ERR_INCOMPATIBLE_VERSION ->
                throw new IOException("incompatible version: " + err.message());
            default ->
                throw new IOException("peer error code=" + err.code() + " message=" + err.message());
        }
    }

    private static void writeAt(FileChannel ch, ByteBuffer buf, long position) throws IOException {
        long pos = position;
        while (buf.hasRemaining()) {
            int written = ch.write(buf, pos);
            if (written < 0) {
                throw new IOException("FileChannel.write returned " + written + " at pos=" + pos);
            }
            pos += written;
        }
    }
}
