package dev.netcopy.server.tcp;

import dev.netcopy.config.PathResolver;
import dev.netcopy.config.TokenGate;
import dev.netcopy.hash.Hasher;
import dev.netcopy.hash.Xxh3Hasher;
import dev.netcopy.transfer.Manifest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

/**
 * Per-connection state machine for the TCP data plane.
 *
 * <p>Conversation:
 * <ol>
 *   <li>Read first frame, expect {@link Frame.Hello}. Reject {@code protoVer < 1} with
 *       {@link FrameCodec#ERR_INCOMPATIBLE_VERSION}; validate the token via
 *       {@link TokenGate#matches(String)}, reject mismatch with
 *       {@link FrameCodec#ERR_UNAUTHORIZED}. The negotiated version is
 *       {@code min(client.protoVer, SERVER_PROTO_VER)} and reported back in
 *       {@link Frame.HelloOk} so the client knows which trailer format to expect.</li>
 *   <li>Loop:
 *     <ul>
 *       <li>{@link Frame.Bye} or EOF — close gracefully.</li>
 *       <li>{@link Frame.Request} — resolve {@code manifestId} → {@link Manifest},
 *           {@code fileId} → entry, validate {@code offset}/{@code length}, then stream the byte
 *           range using whichever variant the negotiated version selects (see below).
 *           Errors map to {@link FrameCodec#ERR_NOT_FOUND}/{@link FrameCodec#ERR_BAD_REQUEST}/
 *           {@link FrameCodec#ERR_INTERNAL}.</li>
 *       <li>Anything else — {@link Frame.Err} with {@link FrameCodec#ERR_BAD_REQUEST} and
 *           {@code continue}; do not break the connection.</li>
 *     </ul>
 *   </li>
 * </ol>
 *
 * <h2>Hashing + streaming variants</h2>
 *
 * <p><strong>v2 (default since v0.3.0)</strong> — single-pass. The byte range is read once in
 * {@value #DATA_CHUNK_BYTES} chunks; every chunk is simultaneously written to the wire and
 * fed through a streaming {@link Xxh3Hasher}. {@link Frame.DataHead} goes out first with an
 * all-zero sentinel {@code xxh3} (the receiver ignores it on v2), DATA frames carry the body,
 * and the real digest arrives in a trailing {@link Frame.DataEndV2}. One pass over the bytes
 * — meaningful on cold-cache HDDs where the v1 second read paid full seek cost.
 *
 * <p><strong>v1 (legacy)</strong> — two passes. Read the range once into a streaming
 * {@link Xxh3Hasher} to compute the digest; write {@link Frame.DataHead} carrying the digest;
 * re-read the same range (typically from page cache) and ship it as a sequence of
 * {@link Frame.Data} frames followed by {@link Frame.DataEnd}. Hash-before-body is wire-
 * compatible with simpler clients but doubles disk read load on the source. Selected
 * automatically when the client speaks v1 — old clients keep working.
 */
final class TcpConnectionHandler {

    private static final Logger log = LoggerFactory.getLogger(TcpConnectionHandler.class);

    /** Per-DATA-frame body size. 256 KiB is well under {@link FrameCodec#MAX_DATA_PAYLOAD}. */
    static final int DATA_CHUNK_BYTES = 256 * 1024;

    /**
     * Highest protocol version this server speaks. The negotiated version per connection is
     * {@code min(hello.protoVer, SERVER_PROTO_VER)} — older clients (v1) keep working,
     * newer ones (v2) opt into the single-pass hash + {@link Frame.DataEndV2} path.
     *
     * <p>v1: source double-reads the file (one pass to compute XXH3, one pass to stream).
     *  v2: source reads once, hashing inline; XXH3 trailers in {@code DataEndV2}.
     */
    static final byte SERVER_PROTO_VER = 2;

    /** Sentinel hash used in v2's {@link Frame.DataHead#xxh3()} — receivers ignore it and
     *  read the real digest from the trailing {@link Frame.DataEndV2}. */
    private static final byte[] ZERO_HASH = new byte[16];

    /**
     * Wall-clock deadline for an unauthenticated client to deliver its HELLO frame. A
     * Slowloris-style attacker that opens TCP and sends a single byte (or nothing) would
     * otherwise hold a virtual thread + an FD indefinitely. SocketChannel in blocking mode
     * doesn't honour SO_TIMEOUT (that's a Socket-level facility), so we implement the deadline
     * as a watchdog that force-closes the channel if HELLO hasn't completed in time.
     */
    private static final long HELLO_TIMEOUT_MS = 30_000L;

    private final TokenGate tokens;
    private final PathResolver resolver;
    private final Function<UUID, Optional<Manifest>> manifests;
    private final dev.netcopy.metrics.ServeMetrics metrics;

    TcpConnectionHandler(TokenGate tokens,
                         PathResolver resolver,
                         Function<UUID, Optional<Manifest>> manifests) {
        this(tokens, resolver, manifests, new dev.netcopy.metrics.ServeMetrics());
    }

    TcpConnectionHandler(TokenGate tokens,
                         PathResolver resolver,
                         Function<UUID, Optional<Manifest>> manifests,
                         dev.netcopy.metrics.ServeMetrics metrics) {
        this.tokens = tokens;
        this.resolver = resolver;
        this.manifests = manifests;
        this.metrics = metrics;
    }

    /**
     * Drives the conversation on {@code client} until the client says BYE, the connection is
     * closed, or an unrecoverable error occurs. The caller is responsible for closing
     * {@code client} when this method returns.
     */
    void handle(SocketChannel client) {
        // Watchdog: force-close the channel if HELLO doesn't arrive within HELLO_TIMEOUT_MS.
        // A virtual thread is the cheapest possible timer here (~kilobytes of stack, no
        // shared scheduler state). The handshakeDone flag is checked when the watchdog
        // wakes up — if HELLO already succeeded, the close is skipped.
        final java.util.concurrent.atomic.AtomicBoolean handshakeDone =
            new java.util.concurrent.atomic.AtomicBoolean(false);
        Thread watchdog = Thread.ofVirtual().name("tcp-hello-watchdog").start(() -> {
            try {
                Thread.sleep(HELLO_TIMEOUT_MS);
            } catch (InterruptedException ie) {
                return;
            }
            if (!handshakeDone.get() && client.isOpen()) {
                log.warn("handshake: timing out client {} after {}ms — no HELLO seen",
                         remoteOf(client), HELLO_TIMEOUT_MS);
                try { client.close(); } catch (IOException ignored) { /* swallow */ }
            }
        });
        try {
            byte negotiatedVer = performHandshake(client);
            handshakeDone.set(true);
            watchdog.interrupt();
            if (negotiatedVer < 0) {
                return;
            }
            mainLoop(client, negotiatedVer);
        } catch (ClosedChannelException e) {
            // Expected on shutdown / client disconnect / HELLO watchdog firing.
            log.debug("connection closed", e);
        } catch (IOException e) {
            log.debug("connection IO error", e);
        } finally {
            handshakeDone.set(true);
            watchdog.interrupt();
        }
    }

    /**
     * @return negotiated protocol version (≥1) on success, or {@code -1} if the client
     *         disconnected / sent a malformed HELLO and we already responded with an Err.
     */
    private byte performHandshake(SocketChannel client) throws IOException {
        String remote = remoteOf(client);
        Frame first;
        try {
            first = FrameCodec.read(client);
        } catch (EOFException e) {
            log.info("handshake: client {} closed before HELLO", remote);
            return -1;
        }
        if (first == null) {
            log.info("handshake: client {} closed before HELLO (null frame)", remote);
            return -1;
        }
        if (!(first instanceof Frame.Hello hello)) {
            log.warn("handshake: client {} sent non-HELLO frame type=0x{}",
                remote, String.format("%02x", first.type() & 0xFF));
            tryWrite(client, new Frame.Err(0, FrameCodec.ERR_BAD_REQUEST,
                "expected HELLO as first frame"));
            return -1;
        }
        // Reject only if client speaks something we can't downgrade to. v1+ is fine — we
        // negotiate to min(client, SERVER_PROTO_VER).
        if (hello.protoVer() < 1) {
            log.warn("handshake: client {} unsupported protoVer={}", remote, hello.protoVer() & 0xFF);
            tryWrite(client, new Frame.Err(0, FrameCodec.ERR_INCOMPATIBLE_VERSION,
                "unsupported protoVer: " + (hello.protoVer() & 0xFF)));
            return -1;
        }
        if (!tokens.matches(hello.token())) {
            log.warn("handshake: client {} unauthorized (bad token)", remote);
            tryWrite(client, new Frame.Err(0, FrameCodec.ERR_UNAUTHORIZED, "unauthorized"));
            return -1;
        }
        // Negotiate down to the lower of what we and the client can both speak. We respond
        // with the negotiated version in HelloOk so the client knows which trailer format
        // to expect (DataEnd v1 vs DataEndV2 v2).
        byte negotiated = (byte) Math.min(SERVER_PROTO_VER & 0xFF, hello.protoVer() & 0xFF);
        FrameCodec.write(client, new Frame.HelloOk(negotiated));
        log.info("handshake: client {} HELLO ok (clientVer={}, negotiated=v{})",
                 remote, hello.protoVer() & 0xFF, negotiated & 0xFF);
        return negotiated;
    }

    private void mainLoop(SocketChannel client, byte negotiatedVer) throws IOException {
        while (!Thread.currentThread().isInterrupted()) {
            Frame frame;
            try {
                frame = FrameCodec.read(client);
            } catch (EOFException e) {
                return;
            }
            if (frame == null) {
                return;
            }
            switch (frame) {
                case Frame.Bye _ -> {
                    return;
                }
                case Frame.Request req -> handleRequest(client, req, negotiatedVer);
                default -> tryWrite(client, new Frame.Err(0, FrameCodec.ERR_BAD_REQUEST,
                    "unexpected frame type: " + (frame.type() & 0xFF)));
            }
        }
    }

    private void handleRequest(SocketChannel client, Frame.Request req, byte negotiatedVer) throws IOException {
        log.info("REQUEST reqId={} manifest={} fileId={} offset={} length={}",
            req.reqId(), req.manifestId(), req.fileId(), req.offset(), req.length());
        Optional<Manifest> manifestOpt = manifests.apply(req.manifestId());
        if (manifestOpt.isEmpty()) {
            log.warn("REQUEST reqId={}: manifest {} not found", req.reqId(), req.manifestId());
            FrameCodec.write(client, new Frame.Err(req.reqId(), FrameCodec.ERR_NOT_FOUND,
                "manifest not found"));
            return;
        }
        Manifest manifest = manifestOpt.get();

        Manifest.Entry entry = findEntry(manifest, req.fileId());
        if (entry == null) {
            FrameCodec.write(client, new Frame.Err(req.reqId(), FrameCodec.ERR_NOT_FOUND,
                "file not found"));
            return;
        }
        if (entry.type() != Manifest.EntryType.FILE) {
            FrameCodec.write(client, new Frame.Err(req.reqId(), FrameCodec.ERR_BAD_REQUEST,
                "entry is not a file: " + entry.type().wireName()));
            return;
        }

        long size = entry.size();
        if (req.offset() < 0 || req.length() < 0
                || req.offset() > size
                || req.length() > size - req.offset()) {
            FrameCodec.write(client, new Frame.Err(req.reqId(), FrameCodec.ERR_BAD_REQUEST,
                "offset/length out of range: offset=" + req.offset()
                    + ", length=" + req.length() + ", size=" + size));
            return;
        }

        Path absPath;
        try {
            Path root = resolver.sharedRoot(manifest.rootIdx());
            // baseSubdir + relPath: relPath in v0.2.5+ manifests is relative to the user's
            // navigation breadcrumb, not the shared root. Pre-v0.2.5 manifests have an empty
            // baseSubdir so the join collapses to just relPath — fully backward compatible.
            String prefix = manifest.baseSubdir();
            String fullRel = (prefix == null || prefix.isEmpty())
                ? entry.relPath()
                : prefix + "/" + entry.relPath();
            absPath = resolver.resolve(root, fullRel);
        } catch (IndexOutOfBoundsException | SecurityException | IllegalArgumentException e) {
            FrameCodec.write(client, new Frame.Err(req.reqId(), FrameCodec.ERR_INTERNAL,
                "could not resolve path: " + e.getMessage()));
            return;
        }

        // Verify the resolved absPath is a regular file via NOFOLLOW_LINKS — combined with the
        // ManifestRoutes.handleRegister symlink-traversal guard this stops an authenticated
        // peer from causing the source to read out-of-root content via a symlink that lives
        // anywhere along the path. We do the check here too because the manifest could have
        // come in via /api/manifest (planner) which also doesn't follow symlinks but the entry
        // could be stale if the FS changed since planning.
        try {
            java.nio.file.attribute.BasicFileAttributes attrs = java.nio.file.Files.readAttributes(
                absPath, java.nio.file.attribute.BasicFileAttributes.class,
                java.nio.file.LinkOption.NOFOLLOW_LINKS);
            if (!attrs.isRegularFile()) {
                FrameCodec.write(client, new Frame.Err(req.reqId(), FrameCodec.ERR_NOT_FOUND,
                    "not a regular file: " + entry.relPath()));
                return;
            }
        } catch (IOException ioe) {
            FrameCodec.write(client, new Frame.Err(req.reqId(), FrameCodec.ERR_NOT_FOUND,
                "file missing on disk: " + entry.relPath()));
            return;
        }

        metrics.enterInFlight();
        long[] streamTimings = new long[2]; // [readNanos, writeNanos] — out-param hack
        try (FileChannel fc = FileChannel.open(absPath, StandardOpenOption.READ,
                java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            if (negotiatedVer >= 2) {
                // Single-pass: stream and hash in one walk over the bytes. DataHead's xxh3
                // is zeroed (receiver ignores it on v2), real hash goes in DataEndV2.
                FrameCodec.write(client, new Frame.DataHead(req.reqId(), req.length(), ZERO_HASH));
                byte[] xxh3 = streamAndHashRange(client, fc, req.reqId(),
                    req.offset(), req.length(), streamTimings);
                FrameCodec.write(client, new Frame.DataEndV2(req.reqId(), xxh3));
                // hashNanos is folded into readNanos for v2 (we hashed inline). Keep the
                // metric column populated so the UI's "Serve hash time" doesn't sit at zero
                // and look broken — report it as 0 explicitly so the chart shows the
                // dramatic drop after upgrade.
                metrics.recordRequest(0L, streamTimings[0], streamTimings[1], req.length());
            } else {
                // v1 legacy: two passes. First hash, then stream the same bytes again
                // (typically from page cache). Doubles cold-disk read load on the source.
                long hashStart = System.nanoTime();
                byte[] xxh3 = hashRange(fc, req.offset(), req.length());
                long hashNanos = System.nanoTime() - hashStart;
                FrameCodec.write(client, new Frame.DataHead(req.reqId(), req.length(), xxh3));
                streamRange(client, fc, req.reqId(), req.offset(), req.length(), streamTimings);
                FrameCodec.write(client, new Frame.DataEnd(req.reqId()));
                metrics.recordRequest(hashNanos, streamTimings[0], streamTimings[1], req.length());
            }
        } catch (java.nio.file.NoSuchFileException e) {
            metrics.incError();
            FrameCodec.write(client, new Frame.Err(req.reqId(), FrameCodec.ERR_NOT_FOUND,
                "file missing on disk: " + entry.relPath()));
        } catch (IOException e) {
            // Try to surface the error; if the socket itself is gone the write will throw and
            // we propagate so the outer loop can clean up.
            metrics.incError();
            log.warn("IO error serving reqId={} fileId={}", req.reqId(), req.fileId(), e);
            FrameCodec.write(client, new Frame.Err(req.reqId(), FrameCodec.ERR_INTERNAL,
                "io error: " + e.getClass().getSimpleName()));
        } finally {
            metrics.exitInFlight();
        }
    }

    private static Manifest.Entry findEntry(Manifest manifest, String fileId) {
        if (fileId == null) return null;
        for (Manifest.Entry e : manifest.entries()) {
            if (fileId.equals(e.id())) {
                return e;
            }
        }
        return null;
    }

    /**
     * Streaming xxh3-128 over the byte range. Reads sequentially in {@value #DATA_CHUNK_BYTES}
     * chunks; total memory footprint per request is one heap buffer of that size.
     */
    private static byte[] hashRange(FileChannel fc, long offset, long length) throws IOException {
        Hasher hasher = new Xxh3Hasher();
        if (length == 0) {
            return hasher.digest();
        }
        ByteBuffer buf = ByteBuffer.allocate(DATA_CHUNK_BYTES);
        long remaining = length;
        long pos = offset;
        while (remaining > 0) {
            int wanted = (int) Math.min(buf.capacity(), remaining);
            buf.clear();
            buf.limit(wanted);
            int got = fc.read(buf, pos);
            if (got < 0) {
                throw new EOFException("unexpected EOF reading file at offset=" + pos);
            }
            if (got == 0) {
                // Defensive: a zero read with positional FileChannel.read should not occur on a
                // regular file unless the file shrunk between size check and read. Treat as EOF.
                throw new EOFException("zero-length read at offset=" + pos);
            }
            buf.flip();
            hasher.update(buf);
            pos += got;
            remaining -= got;
        }
        return hasher.digest();
    }

    /**
     * Reads the byte range from disk and ships it as a sequence of {@link Frame.Data} frames
     * each carrying ≤ {@value #DATA_CHUNK_BYTES} payload bytes. Reuses one heap buffer for the
     * disk read; each {@link Frame.Data} gets a fresh trimmed array (the codec keeps no
     * reference once the frame is written).
     */
    private static void streamRange(SocketChannel client, FileChannel fc, int reqId,
                                    long offset, long length,
                                    long[] outReadAndWriteNanos) throws IOException {
        if (length == 0) {
            return;
        }
        ByteBuffer buf = ByteBuffer.allocate(DATA_CHUNK_BYTES);
        long remaining = length;
        long pos = offset;
        long readNanosTotal = 0L;
        long writeNanosTotal = 0L;
        while (remaining > 0) {
            int wanted = (int) Math.min(buf.capacity(), remaining);
            buf.clear();
            buf.limit(wanted);
            long t0 = System.nanoTime();
            int got = fc.read(buf, pos);
            readNanosTotal += System.nanoTime() - t0;
            if (got < 0) {
                throw new EOFException("unexpected EOF reading file at offset=" + pos);
            }
            if (got == 0) {
                throw new EOFException("zero-length read at offset=" + pos);
            }
            byte[] body = new byte[got];
            buf.flip();
            buf.get(body);
            long w0 = System.nanoTime();
            FrameCodec.write(client, new Frame.Data(reqId, body));
            writeNanosTotal += System.nanoTime() - w0;
            pos += got;
            remaining -= got;
        }
        if (outReadAndWriteNanos != null && outReadAndWriteNanos.length >= 2) {
            outReadAndWriteNanos[0] = readNanosTotal;
            outReadAndWriteNanos[1] = writeNanosTotal;
        }
    }

    /**
     * v2 single-pass: reads the byte range from disk ONCE, ships it as {@link Frame.Data}
     * frames AND feeds the bytes through a streaming XXH3-128 hasher in lockstep. Returns
     * the final 16-byte digest the caller embeds in {@link Frame.DataEndV2}.
     *
     * <p>The motivation is that v1's separate {@link #hashRange} pre-pass, on a cold-cache
     * HDD source with many concurrent chunk requests, doubles disk-read latency: the first
     * pass is seek-bound at ~3 MB/s per chunk, the second pass is fast (page cache) but
     * we already paid for the cold seeks. Doing both in one walk halves HDD load.
     */
    private static byte[] streamAndHashRange(SocketChannel client, FileChannel fc, int reqId,
                                             long offset, long length,
                                             long[] outReadAndWriteNanos) throws IOException {
        Hasher hasher = new Xxh3Hasher();
        if (length == 0) {
            return hasher.digest();
        }
        ByteBuffer buf = ByteBuffer.allocate(DATA_CHUNK_BYTES);
        long remaining = length;
        long pos = offset;
        long readNanosTotal = 0L;
        long writeNanosTotal = 0L;
        while (remaining > 0) {
            int wanted = (int) Math.min(buf.capacity(), remaining);
            buf.clear();
            buf.limit(wanted);
            long t0 = System.nanoTime();
            int got = fc.read(buf, pos);
            readNanosTotal += System.nanoTime() - t0;
            if (got < 0) {
                throw new EOFException("unexpected EOF reading file at offset=" + pos);
            }
            if (got == 0) {
                throw new EOFException("zero-length read at offset=" + pos);
            }
            byte[] body = new byte[got];
            buf.flip();
            buf.get(body);
            // Hash the bytes we just read; they're going out on the next line. Single pass.
            hasher.update(body, 0, got);
            long w0 = System.nanoTime();
            FrameCodec.write(client, new Frame.Data(reqId, body));
            writeNanosTotal += System.nanoTime() - w0;
            pos += got;
            remaining -= got;
        }
        if (outReadAndWriteNanos != null && outReadAndWriteNanos.length >= 2) {
            outReadAndWriteNanos[0] = readNanosTotal;
            outReadAndWriteNanos[1] = writeNanosTotal;
        }
        return hasher.digest();
    }

    private static String remoteOf(SocketChannel client) {
        try {
            return String.valueOf(client.getRemoteAddress());
        } catch (IOException e) {
            return "?";
        }
    }

    /**
     * Best-effort write — used when we want to surface an error on a connection that is already
     * about to be closed. A failure to deliver the error frame is intentionally swallowed.
     */
    private static void tryWrite(SocketChannel client, Frame frame) {
        try {
            FrameCodec.write(client, frame);
        } catch (IOException e) {
            log.debug("failed to write {} on already-failing connection", frame.getClass().getSimpleName(), e);
        }
    }
}
