package dev.netcopy.transfer;

import dev.netcopy.server.tcp.Frame;
import dev.netcopy.server.tcp.FrameCodec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.EOFException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.channels.SocketChannel;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Bounded pool of long-lived TCP connections to a single peer's blob-data port.
 *
 * <p>Each entry is a {@link SocketChannel} that has already completed the
 * {@link Frame.Hello} / {@link Frame.HelloOk} handshake — opening a connection is "do all the
 * setup work" so that callers acquiring a leased connection can immediately send a
 * {@link Frame.Request}.
 *
 * <p>Sizing &amp; lifecycle:
 * <ul>
 *   <li>Pool size is fixed at construction. Connections are <em>created lazily</em>: the first
 *       N {@link #acquire()} calls each open a fresh socket, until the live count reaches the
 *       configured ceiling.</li>
 *   <li>Once the ceiling is reached and all connections are leased, further {@link #acquire()}
 *       callers block until a connection is {@link #release(SocketChannel) released} or
 *       {@link #discard(SocketChannel) discarded}.</li>
 *   <li>{@link #discard(SocketChannel)} closes the socket and decrements the live count, freeing
 *       a slot for a fresh connect on the next acquire.</li>
 *   <li>{@link #close()} drains every idle connection (best-effort {@link Frame.Bye} + close)
 *       and rejects subsequent acquires.</li>
 * </ul>
 *
 * <p>Thread-safety: a single {@link ReentrantLock} guards the idle queue and the live counter; a
 * {@link Condition} backs the blocking acquire path. This keeps the bookkeeping trivial and is
 * not a hot path — the pool is in the call path of network I/O, which dominates over any lock
 * contention.
 */
final class TcpConnectionPool implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(TcpConnectionPool.class);

    /** Protocol version this client speaks; matches {@code TcpConnectionHandler.SERVER_PROTO_VER}. */
    static final byte CLIENT_PROTO_VER = 1;

    private final String peerHost;
    private final int peerPort;
    private final String token;
    private final int poolSize;

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition slotAvailable = lock.newCondition();
    private final Deque<SocketChannel> idle = new ArrayDeque<>();
    /** Live (handed-out) sockets, tracked so {@link #close()} can forcefully abort them when
     *  the user clicks Pause / Cancel — without this, in-flight reads on a 100 Mbit link
     *  would tail for ~40-50 s before {@code pauseRequested} is honoured by the puller's
     *  drain loop. Closing the underlying socket makes {@code FrameCodec.read} throw
     *  IOException immediately so chunk workers fail fast and the puller's outcome turns
     *  PAUSED in 1-2 s instead of tens of seconds. */
    private final java.util.Set<SocketChannel> leased =
        java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** Number of live connections (idle + leased). Bounded by {@link #poolSize}. */
    private int live;
    private boolean closed;

    /** Last observed acquire wait time (nanos), exposed for the puller's metrics so it can
     *  attribute "we wait for a free socket" time separately from wire/fsync. Each acquire
     *  call atomically writes here on success; readers see the most-recent value. */
    private final java.util.concurrent.atomic.AtomicLong lastAcquireWaitNanos =
        new java.util.concurrent.atomic.AtomicLong();

    public long lastAcquireWaitNanos() {
        return lastAcquireWaitNanos.get();
    }

    TcpConnectionPool(String peerHost, int peerPort, String token, int poolSize) {
        if (peerHost == null || peerHost.isEmpty()) {
            throw new IllegalArgumentException("peerHost must be non-empty");
        }
        if (peerPort <= 0 || peerPort > 0xFFFF) {
            throw new IllegalArgumentException("peerPort out of range: " + peerPort);
        }
        if (token == null || token.isEmpty()) {
            throw new IllegalArgumentException("token must be non-empty");
        }
        if (poolSize <= 0) {
            throw new IllegalArgumentException("poolSize must be > 0, got " + poolSize);
        }
        this.peerHost = peerHost;
        this.peerPort = peerPort;
        this.token = token;
        this.poolSize = poolSize;
    }

    int poolSize() {
        return poolSize;
    }

    /**
     * Borrow a ready-to-use, handshake-complete connection. Returns immediately if an idle
     * connection is available; otherwise opens a new one if the live count is below the pool
     * ceiling; otherwise blocks until another caller releases or discards a connection.
     */
    SocketChannel acquire() throws IOException {
        long startNanos = System.nanoTime();
        lock.lock();
        try {
            while (true) {
                if (closed) {
                    throw new IOException("connection pool closed");
                }
                SocketChannel sc = idle.pollFirst();
                if (sc != null) {
                    lastAcquireWaitNanos.set(System.nanoTime() - startNanos);
                    leased.add(sc);
                    return sc;
                }
                if (live < poolSize) {
                    // Reserve the slot before doing the blocking connect so that concurrent
                    // acquirers see the new live count and don't all rush to open sockets.
                    live++;
                    lock.unlock();
                    try {
                        SocketChannel fresh = openAndHandshake();
                        lastAcquireWaitNanos.set(System.nanoTime() - startNanos);
                        leased.add(fresh);
                        return fresh;
                    } catch (IOException | RuntimeException e) {
                        // Connect/handshake failed — release the slot we reserved.
                        lock.lock();
                        try {
                            live--;
                            slotAvailable.signal();
                        } finally {
                            lock.unlock();
                        }
                        // Re-enter the loop with a fresh acquire attempt after re-locking.
                        if (e instanceof IOException ioe) {
                            throw ioe;
                        }
                        throw (RuntimeException) e;
                    }
                }
                // Pool fully leased — wait for a slot.
                try {
                    slotAvailable.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted while waiting for connection", e);
                }
            }
        } finally {
            // The "lock.unlock()" inside the success path above takes us out of the locked
            // region, so we may not be holding the lock here. Guard accordingly.
            if (lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    /**
     * Return a healthy connection to the idle queue for reuse.
     */
    void release(SocketChannel sc) {
        if (sc == null) return;
        leased.remove(sc);
        lock.lock();
        try {
            if (closed) {
                // Don't add to idle when closed; close right here.
                closeQuietly(sc);
                return;
            }
            idle.addLast(sc);
            slotAvailable.signal();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Drop a (presumed broken) connection: close it and free its slot so the next acquire can
     * open a fresh one. Safe to call with a connection that was never released.
     */
    void discard(SocketChannel sc) {
        if (sc == null) return;
        leased.remove(sc);
        closeQuietly(sc);
        lock.lock();
        try {
            live--;
            slotAvailable.signal();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Drain all idle connections (sending {@link Frame.Bye} best-effort) and prevent further
     * acquires. Leased connections are not touched here — when their owner eventually calls
     * {@link #release(SocketChannel)} or {@link #discard(SocketChannel)} the connection will be
     * closed by those methods because {@link #closed} is {@code true}.
     */
    @Override
    public void close() {
        lock.lock();
        try {
            if (closed) return;
            closed = true;
            SocketChannel sc;
            while ((sc = idle.pollFirst()) != null) {
                trySendBye(sc);
                closeQuietly(sc);
                live--;
            }
            slotAvailable.signalAll();
        } finally {
            lock.unlock();
        }
        // Aggressively close every still-leased connection so any in-flight FrameCodec.read /
        // socketChannel.write currently blocked on those sockets bombs out with IOException
        // immediately. Without this, a Pause click would have to wait for every in-flight chunk
        // to drain naturally — on a 100 Mbit link with 16 × 32 MiB in flight that's ~50 s
        // before pauseRequested actually takes effect. Worker threads' subsequent acquire()
        // calls hit `closed=true` and throw, so retries fail fast instead of looping.
        for (SocketChannel sc : leased) {
            closeQuietly(sc);
        }
        leased.clear();
    }

    // --------------------------------------------------------------------------------------------

    /** Connect timeout (ms) used to bail out fast if the peer is unreachable. */
    private static final int CONNECT_TIMEOUT_MS = 10_000;

    private SocketChannel openAndHandshake() throws IOException {
        log.info("tcp pool: connecting to {}:{} (HELLO handshake)", peerHost, peerPort);
        SocketChannel sc = SocketChannel.open();
        boolean ok = false;
        try {
            sc.configureBlocking(true);
            // Use Socket.connect(addr, timeout) so an unreachable peer fails in seconds rather
            // than after the kernel's tcp_syn_retries budget (~3 minutes).
            sc.socket().connect(new InetSocketAddress(peerHost, peerPort), CONNECT_TIMEOUT_MS);
            log.info("tcp pool: TCP connected to {}:{}, sending HELLO", peerHost, peerPort);
            FrameCodec.write(sc, new Frame.Hello(CLIENT_PROTO_VER, token));
            log.info("tcp pool: HELLO sent to {}:{}, awaiting HELLO_OK", peerHost, peerPort);
            Frame reply;
            try {
                reply = FrameCodec.read(sc);
            } catch (EOFException e) {
                throw new IOException("peer closed connection during HELLO", e);
            }
            if (reply == null) {
                throw new IOException("peer closed connection during HELLO");
            }
            if (reply instanceof Frame.Err err) {
                throw new IOException(
                    "peer rejected HELLO: code=" + err.code() + " message=" + err.message());
            }
            if (!(reply instanceof Frame.HelloOk helloOk)) {
                throw new IOException(
                    "expected HELLO_OK, got " + reply.getClass().getSimpleName());
            }
            if (helloOk.serverProtoVer() != CLIENT_PROTO_VER) {
                throw new IOException(
                    "incompatible serverProtoVer=" + (helloOk.serverProtoVer() & 0xFF));
            }
            log.info("tcp pool: HELLO_OK received from {}:{} (serverProtoVer={})",
                peerHost, peerPort, helloOk.serverProtoVer() & 0xFF);
            ok = true;
            return sc;
        } finally {
            if (!ok) {
                closeQuietly(sc);
            }
        }
    }

    private static void trySendBye(SocketChannel sc) {
        try {
            FrameCodec.write(sc, new Frame.Bye());
        } catch (IOException e) {
            log.debug("failed to send BYE on idle socket during pool close", e);
        }
    }

    private static void closeQuietly(SocketChannel sc) {
        try {
            sc.close();
        } catch (IOException e) {
            log.debug("failed to close socket cleanly", e);
        }
    }
}
