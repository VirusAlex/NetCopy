package dev.netcopy.server;

import dev.netcopy.config.PathResolver;
import dev.netcopy.hash.Xxh3Hasher;
import dev.netcopy.transfer.Manifest;
import io.javalin.Javalin;
import io.javalin.http.Context;
import io.javalin.http.HttpStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Registers the HTTP data-plane endpoints for serving manifest-backed blob bytes.
 *
 * <h2>Endpoint</h2>
 * <pre>{@code GET /api/blob/{manifestId}/{fileId}}</pre>
 * Returns the bytes of the file identified by {@code (manifestId, fileId)}, optionally restricted
 * to a single byte range via the {@code Range: bytes=START-END} request header.
 *
 * <ul>
 *   <li>No {@code Range} header → {@code 200 OK} with the full file body and a correct
 *       {@code Content-Length}.</li>
 *   <li>Valid {@code Range: bytes=START-END} →
 *       {@code 206 Partial Content} with body {@code [START, END]} (inclusive),
 *       {@code Content-Range: bytes START-END/TOTAL} and {@code Content-Length: END-START+1}.</li>
 *   <li>Invalid range (e.g. {@code START} negative, {@code END < START}, or {@code END >= size})
 *       → {@code 416 Range Not Satisfiable} with {@code Content-Range: bytes &#42;/TOTAL}.</li>
 *   <li>Unknown {@code manifestId} or {@code fileId} → {@code 404 Not Found}.</li>
 *   <li>Entry exists but is not a {@code FILE} (i.e. it is a directory or symlink) →
 *       {@code 404 Not Found} (only file blobs are addressable through this endpoint).</li>
 * </ul>
 *
 * <h2>{@code X-Chunk-Hash}</h2>
 * Every successful response carries an {@code X-Chunk-Hash} response header containing the
 * lowercase hex (32 chars) XXH3-128 digest of <strong>the bytes that are about to be written
 * to the response body</strong> — i.e. the requested range, or the entire file when no
 * {@code Range} was supplied. This lets the client verify chunk integrity without trusting the
 * transport.
 *
 * <p>Because HTTP response headers must be flushed before the body, the digest is computed in a
 * dedicated streaming pass over the requested byte range <em>before</em> the body is written.
 * XXH3 is fast (~10 GB/s on commodity x86), so the extra pass is acceptably cheap; the
 * alternative (HTTP trailer headers, computed alongside the body) is both client-hostile and
 * fiddly to wire through Javalin/Jetty. The body itself is then streamed via
 * {@link FileChannel#transferTo(long, long, WritableByteChannel)}, which on Linux degrades to
 * {@code sendfile(2)} when the underlying socket allows it.
 */
public final class BlobHttpRoutes {

    private static final Logger log = LoggerFactory.getLogger(BlobHttpRoutes.class);

    /** Path template for the blob endpoint, including Javalin path-parameter placeholders. */
    public static final String PATH = "/api/blob/{manifestId}/{fileId}";

    /** Header carrying the XXH3-128 digest of the response body bytes. */
    public static final String X_CHUNK_HASH = "X-Chunk-Hash";

    /** Buffer size used by both the streaming hash pass and the transferTo loop. */
    private static final int IO_BUFFER_BYTES = 64 * 1024;

    private BlobHttpRoutes() {}

    /**
     * Wires the {@code /api/blob/...} handler onto {@code app}.
     *
     * @param app       the Javalin instance to register against; must not be {@code null}.
     * @param resolver  resolves an entry's {@code (rootIdx, relPath)} pair to an absolute filesystem
     *                  path under one of the configured shared roots; must not be {@code null}.
     * @param manifests lookup over the in-memory manifest registry; must not be {@code null}.
     * @throws NullPointerException if any argument is {@code null}.
     */
    public static void register(Javalin app, PathResolver resolver, ManifestLookup manifests) {
        Objects.requireNonNull(app, "app");
        Objects.requireNonNull(resolver, "resolver");
        Objects.requireNonNull(manifests, "manifests");
        app.get(PATH, ctx -> handle(ctx, resolver, manifests));
    }

    // ---------------------------------------------------------------------------------------------
    // Handler
    // ---------------------------------------------------------------------------------------------

    private static void handle(Context ctx, PathResolver resolver, ManifestLookup manifests)
        throws IOException {

        // --- Parse manifestId + look up manifest ----------------------------------------------
        UUID manifestId;
        try {
            manifestId = UUID.fromString(ctx.pathParam("manifestId"));
        } catch (IllegalArgumentException ex) {
            ctx.status(HttpStatus.NOT_FOUND).result("manifest not found");
            return;
        }
        Optional<Manifest> manifestOpt = manifests.get(manifestId);
        if (manifestOpt.isEmpty()) {
            ctx.status(HttpStatus.NOT_FOUND).result("manifest not found");
            return;
        }
        Manifest manifest = manifestOpt.get();

        // --- Find the requested entry ----------------------------------------------------------
        String fileId = ctx.pathParam("fileId");
        Manifest.Entry entry = findEntry(manifest, fileId);
        if (entry == null || entry.type() != Manifest.EntryType.FILE) {
            ctx.status(HttpStatus.NOT_FOUND).result("file not found in manifest");
            return;
        }

        // --- Resolve the absolute path under the manifest's shared root -----------------------
        Path sharedRoot = resolver.sharedRoot(manifest.rootIdx());
        Path absPath;
        try {
            // baseSubdir + relPath: see TcpConnectionHandler for the full rationale —
            // v0.2.5+ manifests carry the user's source-side navigation prefix here so the
            // receiver can drop "Media/X.mkv" into "/incoming/X.mkv" instead of the literal
            // "/incoming/Media/X.mkv". Source side has to glue them back together to find
            // the file on disk.
            String prefix = manifest.baseSubdir();
            String fullRel = (prefix == null || prefix.isEmpty())
                ? entry.relPath()
                : prefix + "/" + entry.relPath();
            absPath = resolver.resolve(sharedRoot, fullRel);
        } catch (SecurityException | IllegalArgumentException ex) {
            // The manifest is internally consistent by construction; if resolution fails here it
            // is either a programming error or a tampered manifest. Either way the safe response
            // is 404 — we must not leak the resolved path or the underlying error message.
            log.warn("blob: refusing to serve manifest={} fileId={} relPath={}: {}",
                     manifestId, fileId, entry.relPath(), ex.toString());
            ctx.status(HttpStatus.NOT_FOUND).result("file not found in manifest");
            return;
        }
        // Symlink-safe regular-file check. Files.isRegularFile follows symlinks by default; an
        // attacker who can plant a symlink inside the shared root pointing outside it could
        // serve out-of-root bytes. NOFOLLOW_LINKS plus a toRealPath() containment re-check
        // closes both that and the intermediate-directory-symlink case.
        BasicFileAttributes attrs;
        try {
            attrs = Files.readAttributes(absPath, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (IOException ioe) {
            ctx.status(HttpStatus.NOT_FOUND).result("file not found on disk");
            return;
        }
        if (!attrs.isRegularFile()) {
            ctx.status(HttpStatus.NOT_FOUND).result("file not found on disk");
            return;
        }

        long fileSize = entry.size();
        // Defensive: if the manifest is stale wrt the on-disk size, prefer the actual size for
        // range validation so we never read past EOF. (Reading past EOF would be caught by
        // FileChannel anyway, but failing fast with a clean 416 is friendlier to the client.)
        long actualSize = attrs.size();
        if (actualSize != fileSize) {
            log.warn("blob: manifest size {} differs from on-disk size {} for {}",
                     fileSize, actualSize, absPath);
            fileSize = actualSize;
        }

        // --- Decide range ----------------------------------------------------------------------
        String rangeHeader = ctx.header("Range");
        Range range;
        if (rangeHeader == null || rangeHeader.isBlank()) {
            range = new Range(0L, fileSize == 0 ? -1L : fileSize - 1, false);
        } else {
            Range parsed = parseRange(rangeHeader, fileSize);
            if (parsed == null) {
                ctx.status(HttpStatus.RANGE_NOT_SATISFIABLE);
                ctx.header("Content-Range", "bytes */" + fileSize);
                return;
            }
            range = parsed;
        }

        long contentLength = range.length();

        // --- Compute X-Chunk-Hash over the requested range ------------------------------------
        // Two-pass design: hash first so we can put the digest in a regular response header
        // *before* writing the body. See class javadoc for the rationale.
        String chunkHashHex;
        try (FileChannel ch = FileChannel.open(absPath, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            chunkHashHex = computeRangeHashHex(ch, range.start(), contentLength);
        }

        // --- Set status + headers --------------------------------------------------------------
        if (range.partial()) {
            ctx.status(HttpStatus.PARTIAL_CONTENT);
            ctx.header("Content-Range",
                       "bytes " + range.start() + "-" + range.endInclusive() + "/" + fileSize);
        } else {
            ctx.status(HttpStatus.OK);
        }
        ctx.header("Accept-Ranges", "bytes");
        ctx.header("Content-Type", "application/octet-stream");
        ctx.header("Content-Length", Long.toString(contentLength));
        ctx.header(X_CHUNK_HASH, chunkHashHex);

        // --- Stream the body via FileChannel.transferTo (zero-copy on Linux) ------------------
        if (contentLength == 0L) {
            // Nothing to write; headers carry full information.
            return;
        }
        try (FileChannel ch = FileChannel.open(absPath, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
             OutputStream out = ctx.outputStream();
             WritableByteChannel sink = Channels.newChannel(out)) {
            long position = range.start();
            long remaining = contentLength;
            while (remaining > 0L) {
                long n = ch.transferTo(position, remaining, sink);
                if (n <= 0L) {
                    // transferTo can return 0 in obscure cases (e.g. interrupted I/O); fall back
                    // to a small read+write step so we never spin.
                    n = transferOneBuffer(ch, position, remaining, out);
                    if (n <= 0L) {
                        throw new IOException(
                            "transferTo made no progress at position=" + position
                                + " remaining=" + remaining);
                    }
                }
                position += n;
                remaining -= n;
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private static Manifest.Entry findEntry(Manifest manifest, String fileId) {
        for (Manifest.Entry e : manifest.entries()) {
            if (e.id().equals(fileId)) {
                return e;
            }
        }
        return null;
    }

    /**
     * Parses a single-range {@code Range: bytes=START-END} request header into a {@link Range}.
     * NetCopy's data plane only needs single, fully-specified ranges (the chunk planner emits
     * exactly those), so suffix ranges ({@code bytes=-N}) and open-ended ranges
     * ({@code bytes=N-}) are rejected with 416 to keep the surface area minimal.
     *
     * @return the parsed range, or {@code null} when the header is syntactically valid but
     *     unsatisfiable (e.g. start &gt;= size) or syntactically invalid.
     */
    static Range parseRange(String header, long fileSize) {
        String prefix = "bytes=";
        if (!header.regionMatches(true, 0, prefix, 0, prefix.length())) {
            return null;
        }
        String spec = header.substring(prefix.length()).trim();
        // Multi-range responses are out of scope; a comma signals more than one range.
        if (spec.indexOf(',') >= 0) {
            return null;
        }
        int dash = spec.indexOf('-');
        if (dash < 0) {
            return null;
        }
        String startStr = spec.substring(0, dash).trim();
        String endStr = spec.substring(dash + 1).trim();
        if (startStr.isEmpty() || endStr.isEmpty()) {
            // Suffix or open-ended ranges — explicitly unsupported.
            return null;
        }
        long start;
        long end;
        try {
            start = Long.parseLong(startStr);
            end = Long.parseLong(endStr);
        } catch (NumberFormatException ex) {
            return null;
        }
        if (start < 0L || end < 0L) {
            return null;
        }
        if (start > end) {
            return null;
        }
        if (fileSize == 0L) {
            // Any range against an empty file is unsatisfiable.
            return null;
        }
        if (start >= fileSize) {
            return null;
        }
        if (end >= fileSize) {
            return null;
        }
        return new Range(start, end, true);
    }

    /**
     * Computes the XXH3-128 digest of the byte range {@code [start, start+length)} of {@code ch}
     * and returns it as 32-char lowercase hex.
     */
    private static String computeRangeHashHex(FileChannel ch, long start, long length)
        throws IOException {
        Xxh3Hasher hasher = new Xxh3Hasher();
        if (length <= 0L) {
            return HexFormat.of().formatHex(hasher.digest());
        }
        ByteBuffer buf = ByteBuffer.allocate(IO_BUFFER_BYTES);
        long position = start;
        long remaining = length;
        while (remaining > 0L) {
            buf.clear();
            if (buf.remaining() > remaining) {
                buf.limit((int) remaining);
            }
            int n = ch.read(buf, position);
            if (n < 0) {
                throw new IOException(
                    "unexpected EOF while hashing range; position=" + position
                        + " remaining=" + remaining);
            }
            if (n == 0) {
                // Non-blocking edge case for FileChannel — extraordinarily unlikely on local FS.
                continue;
            }
            buf.flip();
            hasher.update(buf);
            position += n;
            remaining -= n;
        }
        return HexFormat.of().formatHex(hasher.digest());
    }

    /**
     * Fallback path used when {@link FileChannel#transferTo} reports zero progress. Reads at most
     * {@link #IO_BUFFER_BYTES} bytes from {@code ch} at {@code position} and writes them to
     * {@code out}. Returns the number of bytes actually transferred (0 on EOF).
     */
    private static long transferOneBuffer(FileChannel ch, long position, long remaining,
                                          OutputStream out) throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(
            (int) Math.min((long) IO_BUFFER_BYTES, remaining));
        int n = ch.read(buf, position);
        if (n <= 0) {
            return 0L;
        }
        out.write(buf.array(), 0, n);
        return n;
    }

    /**
     * Resolved request range, expressed as an inclusive byte interval {@code [start, endInclusive]}
     * and a flag indicating whether the response should be {@code 206 Partial Content} (true) or
     * {@code 200 OK} (false, i.e. no {@code Range} header was supplied).
     *
     * <p>For an empty file with no {@code Range} header, {@code endInclusive == -1}; in that case
     * {@link #length()} returns 0.
     */
    record Range(long start, long endInclusive, boolean partial) {
        long length() {
            return endInclusive < start ? 0L : endInclusive - start + 1L;
        }
    }
}
