package dev.netcopy.server.tcp;

import dev.netcopy.config.PathResolver;
import dev.netcopy.config.TokenGate;
import dev.netcopy.transfer.Manifest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.channels.AsynchronousCloseException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * TCP data-plane server. Accepts client connections on a dedicated port (separate from the
 * HTTP/REST port), validates the HELLO token, and serves byte ranges from manifest-resolved
 * files.
 *
 * <p>Concurrency model: a single virtual thread runs the accept loop; every accepted connection
 * is dispatched to a fresh virtual thread that owns the {@link SocketChannel} for the lifetime
 * of the conversation. The two responsibilities are split:
 * <ul>
 *   <li>{@link BlobTcpServer} — bind, accept loop, lifecycle, server socket ownership.</li>
 *   <li>{@link TcpConnectionHandler} — per-connection protocol state machine (HELLO, REQUEST,
 *       DATA streaming, BYE, error mapping).</li>
 * </ul>
 *
 * <p>The {@code Function<UUID, Optional<Manifest>>} parameter is intentionally a plain functional
 * type rather than a named interface: T2.2 still owns {@code ManifestRegistry} and lifting a
 * shared interface into this package would create a name collision at wrap-up. Callers can pass
 * either {@code registry::find} or a lambda for tests.
 */
public final class BlobTcpServer implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(BlobTcpServer.class);

    private final String bindAddr;
    private final int port;
    private final TokenGate tokens;
    private final PathResolver resolver;
    private final Function<UUID, Optional<Manifest>> manifests;
    /** Source-side per-request timing accumulator. Exposed so {@code GET /api/metrics} can
     *  publish it; otherwise the source is opaque to the receiver's diagnostic UI. */
    private final dev.netcopy.metrics.ServeMetrics serveMetrics = new dev.netcopy.metrics.ServeMetrics();

    public dev.netcopy.metrics.ServeMetrics serveMetrics() {
        return serveMetrics;
    }

    private volatile ServerSocketChannel ssc;
    private volatile Thread acceptThread;
    private volatile boolean running;
    private volatile int boundPort = -1;

    /**
     * Hard cap on concurrent active connections. Prevents an attacker from opening N FDs
     * worth of idle (or HELLO-incomplete) sockets and starving the server of file
     * descriptors. The HELLO timeout in TcpConnectionHandler caps how long an
     * unauthenticated socket can hold a slot; this is the global ceiling. 1024 is a
     * comfortable headroom over realistic peer-pull traffic (a single peer typically
     * opens chunksPerFile=8 sockets per active file, so 1024 supports ~128 in-flight
     * files concurrently — far above any sensible workload).
     */
    public static final int MAX_CONCURRENT_CONNECTIONS = 1024;

    /** Live connection threads — used to interrupt them on {@link #close()}. */
    private final ConcurrentHashMap<Thread, Boolean> connectionThreads = new ConcurrentHashMap<>();

    public BlobTcpServer(String bindAddr,
                         int port,
                         TokenGate tokens,
                         PathResolver resolver,
                         Function<UUID, Optional<Manifest>> manifests) {
        if (bindAddr == null || bindAddr.isEmpty()) {
            throw new IllegalArgumentException("bindAddr must be non-empty");
        }
        if (port < 0 || port > 0xFFFF) {
            throw new IllegalArgumentException("port out of range: " + port);
        }
        if (tokens == null) {
            throw new IllegalArgumentException("tokens must not be null");
        }
        if (resolver == null) {
            throw new IllegalArgumentException("resolver must not be null");
        }
        if (manifests == null) {
            throw new IllegalArgumentException("manifests must not be null");
        }
        this.bindAddr = bindAddr;
        this.port = port;
        this.tokens = tokens;
        this.resolver = resolver;
        this.manifests = manifests;
    }

    /**
     * Binds the server socket to {@code bindAddr:port} and starts the accept loop in a virtual
     * thread. Returns once the socket is bound; from that point {@link #boundPort()} is callable.
     *
     * @throws IOException           if {@code bind()} fails (port in use, permission, etc.)
     * @throws IllegalStateException if {@link #start()} has already been invoked
     */
    public synchronized void start() throws IOException {
        if (running) {
            throw new IllegalStateException("server already started");
        }
        ServerSocketChannel channel = ServerSocketChannel.open();
        channel.configureBlocking(true);
        try {
            channel.bind(new InetSocketAddress(bindAddr, port));
        } catch (IOException e) {
            // Failure to bind: ensure the channel is not leaked.
            try { channel.close(); } catch (IOException ignored) { /* swallow */ }
            throw e;
        }
        this.ssc = channel;
        this.boundPort = ((InetSocketAddress) channel.getLocalAddress()).getPort();
        this.running = true;
        this.acceptThread = Thread.ofVirtual()
            .name("blob-tcp-accept-" + boundPort)
            .start(this::acceptLoop);
        log.info("BlobTcpServer started on {}:{} (requested port={})", bindAddr, boundPort, port);
    }

    /**
     * @return the actual port the server is bound to. When constructed with {@code port == 0}
     *         the OS assigns an ephemeral port; this method returns that resolved value.
     * @throws IllegalStateException if the server has not yet been started.
     */
    public int boundPort() {
        if (boundPort < 0) {
            throw new IllegalStateException("server not started");
        }
        return boundPort;
    }

    /**
     * Graceful shutdown: stops accepting new connections and interrupts in-flight handlers so
     * they exit their read/write loops promptly. Subsequent calls are no-ops.
     */
    @Override
    public synchronized void close() {
        if (!running && ssc == null) {
            return;
        }
        running = false;

        ServerSocketChannel ch = ssc;
        if (ch != null) {
            try {
                ch.close();
            } catch (IOException e) {
                log.debug("error closing server channel", e);
            }
        }

        Thread accept = acceptThread;
        if (accept != null) {
            try {
                accept.join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        // Interrupt all in-flight handlers; they wake up from blocking read/write with an
        // AsynchronousCloseException / ClosedByInterruptException and exit their loops.
        for (Thread t : connectionThreads.keySet()) {
            t.interrupt();
        }
        // Best-effort wait for handlers to finish.
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        for (Thread t : connectionThreads.keySet()) {
            long remainingNanos = deadlineNanos - System.nanoTime();
            if (remainingNanos <= 0) break;
            try {
                t.join(TimeUnit.NANOSECONDS.toMillis(remainingNanos) + 1);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        connectionThreads.clear();
        ssc = null;
        acceptThread = null;
        log.info("BlobTcpServer stopped (port={})", boundPort);
    }

    private void acceptLoop() {
        TcpConnectionHandler handler = new TcpConnectionHandler(tokens, resolver, manifests, serveMetrics);
        while (running) {
            SocketChannel client;
            try {
                client = ssc.accept();
            } catch (ClosedChannelException e) {
                // ClosedChannelException covers AsynchronousCloseException too — both signal that
                // close() was called concurrently and the accept loop should exit cleanly.
                return;
            } catch (IOException e) {
                if (running) {
                    log.warn("accept() failed", e);
                }
                continue;
            }
            String remote = "?";
            try {
                remote = String.valueOf(client.getRemoteAddress());
            } catch (IOException ignored) { /* best-effort */ }
            // Cap concurrent connections — close incoming over the limit immediately.
            // Done after accept so the kernel SYN queue doesn't back up; dropping at
            // the application layer is fine for a soft cap.
            if (connectionThreads.size() >= MAX_CONCURRENT_CONNECTIONS) {
                log.warn("blob-tcp rejecting accept from {} — at MAX_CONCURRENT_CONNECTIONS={}",
                         remote, MAX_CONCURRENT_CONNECTIONS);
                try { client.close(); } catch (IOException ignored) { /* swallow */ }
                continue;
            }
            log.info("blob-tcp accept from {}", remote);
            String remoteFinal = remote;
            Thread.ofVirtual()
                .name("blob-tcp-conn")
                .start(() -> {
                    Thread self = Thread.currentThread();
                    connectionThreads.put(self, Boolean.TRUE);
                    try {
                        handler.handle(client);
                    } catch (Throwable t) {
                        log.warn("connection handler crashed (remote={})", remoteFinal, t);
                    } finally {
                        connectionThreads.remove(self);
                        try {
                            client.close();
                        } catch (IOException ignored) {
                            /* swallow */
                        }
                    }
                });
        }
    }
}
