package dev.netcopy.transfer;

import dev.netcopy.hash.ChunkVerifier;
import dev.netcopy.hash.HashMismatchException;
import dev.netcopy.hash.Xxh3Hasher;
import dev.netcopy.state.SourceChangedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BiConsumer;

/**
 * HTTP/1.1 implementation of {@link BlobPuller}.
 *
 * <p>Issues {@code GET /api/blob/{manifestId}/{fileId}} against the peer with a single-range
 * {@code Range: bytes=START-END} header, streams the response body into the caller-provided
 * {@link FileChannel} via positional writes (so that multiple workers may write into the same
 * partial concurrently as long as their byte ranges are disjoint), and verifies the
 * authoritative {@code X-Chunk-Hash} response header against the locally-computed XXH3-128
 * digest before returning.
 *
 * <h2>Connection pooling</h2>
 * The puller owns a single {@link HttpClient}, which by default keeps idle HTTP/1.1 connections
 * alive in its internal pool and reuses them across requests. We pin the client to HTTP/1.1
 * explicitly: the data-plane server is Javalin/Jetty and HTTP/1.1 keep-alive plus opportunistic
 * pipelining is what we want here. HTTP/2 multiplexing would put many in-flight chunks on a
 * single TCP socket and squander the bandwidth-aggregating benefit of multiple sockets when the
 * parallel-workers model is in effect.
 *
 * <h2>Status code mapping</h2>
 * <ul>
 *   <li>{@code 200 OK} — accepted only when no {@code Range} header was sent (i.e. {@code length
 *       == 0}, used as "fetch the whole file" sanity path); body is streamed end-to-end.</li>
 *   <li>{@code 206 Partial Content} — expected response for any range request.</li>
 *   <li>{@code 401 Unauthorized} — {@link UnauthorizedException}.</li>
 *   <li>{@code 404 Not Found} — {@link BlobNotFoundException}.</li>
 *   <li>{@code 416 Range Not Satisfiable} — {@link SourceChangedException}; the peer's view of
 *       the source file has shifted since the manifest was issued (its size is now smaller than
 *       the requested range), which is exactly the signal {@code SourceChangedException} carries
 *       to the rest of the pipeline.</li>
 *   <li>Anything else — generic {@link IOException}.</li>
 * </ul>
 *
 * <h2>Hash verification</h2>
 * Bytes are tee'd into a streaming {@link Xxh3Hasher} as they are written to the channel. After
 * the body has been fully consumed, the response's {@code X-Chunk-Hash} header (if present) is
 * decoded from lowercase hex into bytes and compared against the computed digest using
 * {@link ChunkVerifier#verify}. A mismatch raises {@link HashMismatchException}; the absence of
 * the header is tolerated (and only reported in logs at debug level) so that this client remains
 * forward-compatible with peer implementations that may not advertise per-chunk hashes.
 */
public final class HttpBlobPuller implements BlobPuller {

    private static final Logger log = LoggerFactory.getLogger(HttpBlobPuller.class);

    /** Header name used by the data-plane server to advertise the per-chunk XXH3-128 digest. */
    private static final String X_CHUNK_HASH = "X-Chunk-Hash";

    /** Header name carrying the shared NetCopy auth token. */
    private static final String X_TOKEN_HEADER = "X-NetCopy-Token";

    /** Streaming I/O buffer; matches the server-side buffer for symmetry. */
    private static final int IO_BUFFER_BYTES = 64 * 1024;

    /** Observer that does nothing — used when callers don't supply one (tests, defaults). */
    private static final BiConsumer<String, Long> NO_OP_OBSERVER = (fileId, delta) -> { };

    private final URI peerBaseUrl;
    private final String token;
    private final HttpClient client;
    private final boolean ownsClient;
    /** Per-frame bytes observer — see TcpBlobPuller for the contract. */
    private final BiConsumer<String, Long> bytesObserver;

    private volatile boolean closed;

    /**
     * Builds a puller that talks to {@code peerBaseUrl} and authenticates with {@code token}. The
     * underlying {@link HttpClient} is created here (HTTP/1.1, default keep-alive pool) and is
     * shut down by {@link #close()}.
     */
    public HttpBlobPuller(URI peerBaseUrl, String token) {
        this(peerBaseUrl, token, defaultClient(), /* ownsClient */ true, NO_OP_OBSERVER);
    }

    /**
     * Test seam: lets a caller inject a pre-built {@link HttpClient} (e.g. one already configured
     * with a custom executor or follow-redirect policy). The client passed in is treated as
     * <em>borrowed</em> — {@link #close()} will not attempt to shut it down.
     */
    public HttpBlobPuller(URI peerBaseUrl, String token, HttpClient client) {
        this(peerBaseUrl, token, client, /* ownsClient */ false, NO_OP_OBSERVER);
    }

    /**
     * Variant that wires up a per-frame {@code bytesObserver}. See {@code TcpBlobPuller} for the
     * contract.
     */
    public HttpBlobPuller(URI peerBaseUrl, String token,
                          BiConsumer<String, Long> bytesObserver) {
        this(peerBaseUrl, token, defaultClient(), /* ownsClient */ true, bytesObserver);
    }

    private HttpBlobPuller(URI peerBaseUrl, String token, HttpClient client, boolean ownsClient,
                           BiConsumer<String, Long> bytesObserver) {
        this.peerBaseUrl = Objects.requireNonNull(peerBaseUrl, "peerBaseUrl");
        this.token = Objects.requireNonNull(token, "token");
        this.client = Objects.requireNonNull(client, "client");
        this.ownsClient = ownsClient;
        this.bytesObserver = bytesObserver != null ? bytesObserver : NO_OP_OBSERVER;
    }

    private static HttpClient defaultClient() {
        return HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .build();
    }

    // ---------------------------------------------------------------------------------------------
    // BlobPuller
    // ---------------------------------------------------------------------------------------------

    @Override
    public byte[] pullChunk(String manifestId, String fileId,
                            long offset, long length,
                            FileChannel partialChannel,
                            Runnable onFirstByte) throws IOException {
        Objects.requireNonNull(manifestId, "manifestId");
        Objects.requireNonNull(fileId, "fileId");
        Objects.requireNonNull(partialChannel, "partialChannel");
        if (offset < 0L) {
            throw new IllegalArgumentException("offset must be >= 0, got " + offset);
        }
        if (length < 0L) {
            throw new IllegalArgumentException("length must be >= 0, got " + length);
        }
        if (closed) {
            throw new IOException("HttpBlobPuller is closed");
        }

        HttpRequest request = buildRequest(manifestId, fileId, offset, length);

        HttpResponse<InputStream> response;
        try {
            response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while pulling chunk", ex);
        }

        int status = response.statusCode();
        // Drain or close the body before throwing so the connection can return to the pool.
        switch (status) {
            case 200 -> {
                // We only sent a request without Range when length == 0 (sanity / empty chunks).
                // For non-empty Range requests, a 200 response is a contract violation by the peer.
                if (length > 0L && hasRangeHeader(request)) {
                    closeQuietly(response.body());
                    throw new IOException(
                        "peer ignored Range header and returned 200 for chunk "
                            + manifestId + "/" + fileId
                            + " offset=" + offset + " length=" + length);
                }
            }
            case 206 -> {
                // Expected for any Range request; nothing to validate here.
            }
            case 401 -> {
                closeQuietly(response.body());
                throw new UnauthorizedException(
                    "peer rejected request as unauthorized for "
                        + manifestId + "/" + fileId);
            }
            case 404 -> {
                closeQuietly(response.body());
                throw new BlobNotFoundException(
                    "peer has no blob " + manifestId + "/" + fileId);
            }
            case 416 -> {
                closeQuietly(response.body());
                // 416 means the source file shrank below the requested range — the manifest is
                // stale wrt. the current source. SourceChangedException is the existing signal
                // carrying that meaning through the rest of the pipeline.
                throw new SourceChangedException(
                    "peer reported 416 Range Not Satisfiable for "
                        + manifestId + "/" + fileId
                        + " offset=" + offset + " length=" + length
                        + "; source file likely changed since manifest was issued");
            }
            default -> {
                closeQuietly(response.body());
                throw new IOException(
                    "unexpected HTTP status " + status + " for "
                        + manifestId + "/" + fileId);
            }
        }

        // Stream the body into the partial channel and into the hasher in lockstep.
        Xxh3Hasher hasher = new Xxh3Hasher();
        long written = streamBodyToChannel(response.body(), partialChannel, offset, hasher,
                                           fileId, bytesObserver, onFirstByte);
        byte[] computed = hasher.digest();

        if (length > 0L && written != length) {
            throw new IOException(
                "short read from peer: expected " + length + " bytes, got " + written
                    + " for " + manifestId + "/" + fileId);
        }

        // Authoritative server-side hash, when present, must match — otherwise the chunk is bad.
        Optional<String> serverHashHex = response.headers().firstValue(X_CHUNK_HASH);
        if (serverHashHex.isPresent()) {
            byte[] expected;
            try {
                expected = HexFormat.of().parseHex(serverHashHex.get());
            } catch (IllegalArgumentException ex) {
                throw new IOException(
                    "peer sent malformed " + X_CHUNK_HASH + " header: '"
                        + serverHashHex.get() + "'", ex);
            }
            // ChunkVerifier throws HashMismatchException on any difference; let it propagate.
            ChunkVerifier.verify(expected, computed);
        } else if (log.isDebugEnabled()) {
            log.debug("peer omitted {} for {}/{} offset={} length={}",
                X_CHUNK_HASH, manifestId, fileId, offset, length);
        }

        return computed;
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        if (!ownsClient) {
            return;
        }
        // HttpClient added shutdown() in JDK 21; call reflectively so this class still compiles
        // and runs on older JDKs (and degrades gracefully if the runtime lacks the method).
        try {
            HttpClient.class.getMethod("shutdown").invoke(client);
        } catch (NoSuchMethodException ignored) {
            // Pre-JDK-21 runtime; no explicit shutdown API. The client will be GC'd along with us.
        } catch (ReflectiveOperationException ex) {
            log.debug("HttpClient.shutdown() failed; leaving client to be GC'd", ex);
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private HttpRequest buildRequest(String manifestId, String fileId, long offset, long length) {
        // URLEncoder produces application/x-www-form-urlencoded encoding (uses '+' for spaces),
        // not the path-segment encoding the URI spec wants. Patch '+' back to '%20' so the file
        // id round-trips correctly when it contains literal spaces.
        String encodedFileId = URLEncoder.encode(fileId, StandardCharsets.UTF_8).replace("+", "%20");
        URI uri = peerBaseUrl.resolve("/api/blob/" + manifestId + "/" + encodedFileId);

        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
            .GET()
            .header(X_TOKEN_HEADER, token);
        if (length > 0L) {
            builder.header("Range", "bytes=" + offset + "-" + (offset + length - 1L));
        }
        return builder.build();
    }

    /** Whether the outgoing request set a {@code Range} header — used to validate 200 vs 206. */
    private static boolean hasRangeHeader(HttpRequest request) {
        return request.headers().firstValue("Range").isPresent();
    }

    /**
     * Consumes {@code body} fully, writing each chunk into {@code partialChannel} at
     * {@code baseOffset + bytesAlreadyWritten} via positional writes, and feeding the same bytes
     * into {@code hasher}. Returns the total number of bytes transferred.
     */
    private static long streamBodyToChannel(InputStream body, FileChannel partialChannel,
                                            long baseOffset, Xxh3Hasher hasher,
                                            String fileId,
                                            BiConsumer<String, Long> bytesObserver,
                                            Runnable onFirstByte)
        throws IOException {
        long written = 0L;
        byte[] buf = new byte[IO_BUFFER_BYTES];
        boolean firstByteSeen = false;
        try (InputStream in = body) {
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n == 0) {
                    continue; // shouldn't happen with InputStream contract, but be defensive
                }
                if (!firstByteSeen) {
                    firstByteSeen = true;
                    if (onFirstByte != null) {
                        try { onFirstByte.run(); } catch (RuntimeException ignored) { /* swallow */ }
                    }
                }
                hasher.update(buf, 0, n);
                // Fire BEFORE positional write so the meter sees wire arrival even if the disk
                // momentarily stalls; the observer's job is throughput-on-the-wire, not
                // throughput-of-fsynced-bytes.
                try {
                    bytesObserver.accept(fileId, (long) n);
                } catch (RuntimeException ignored) {
                    // Observer must not break the puller; swallow.
                }

                // Positional, looped write — FileChannel is allowed to perform a short write
                // even on local filesystems, so we keep going until the slice is fully drained.
                int writeOff = 0;
                while (writeOff < n) {
                    ByteBuffer slice = ByteBuffer.wrap(buf, writeOff, n - writeOff);
                    int w = partialChannel.write(slice, baseOffset + written + writeOff);
                    if (w <= 0) {
                        throw new IOException(
                            "FileChannel.write made no progress at position="
                                + (baseOffset + written + writeOff));
                    }
                    writeOff += w;
                }
                written += n;
            }
        }
        return written;
    }

    private static void closeQuietly(InputStream stream) {
        if (stream == null) return;
        try {
            stream.close();
        } catch (IOException ignored) {
            // The caller is already in an error path; swallow secondary close failures.
        }
    }
}
