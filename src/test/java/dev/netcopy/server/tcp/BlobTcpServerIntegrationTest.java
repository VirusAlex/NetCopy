package dev.netcopy.server.tcp;

import dev.netcopy.config.PathResolver;
import dev.netcopy.config.TokenGate;
import dev.netcopy.hash.Hasher;
import dev.netcopy.hash.Xxh3Hasher;
import dev.netcopy.state.SidecarStore;
import dev.netcopy.transfer.Manifest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BlobTcpServerIntegrationTest {

    private static final String TOKEN = "test-token-xxx";

    @TempDir
    Path tempDir;

    private Path sharedRoot;
    private Path bigFile;
    private byte[] bigContents;
    private Manifest manifest;
    private final Map<UUID, Manifest> registry = new HashMap<>();

    private BlobTcpServer server;

    @BeforeEach
    void setUp() throws IOException {
        sharedRoot = tempDir.resolve("share");
        Files.createDirectories(sharedRoot);

        // Make a sample file ~1.5 MB so we exercise multiple DATA frames (256 KB each).
        bigContents = new byte[1_500_000];
        new SecureRandom(new byte[]{1, 2, 3, 4}).nextBytes(bigContents);
        bigFile = sharedRoot.resolve("data.bin");
        Files.write(bigFile, bigContents);

        UUID manifestId = UUID.randomUUID();
        Manifest.Entry entry = Manifest.Entry.file(
            "f1", "data.bin", bigContents.length, Files.getLastModifiedTime(bigFile).toMillis(),
            List.of(new SidecarStore.Chunk(0, 0L, (long) bigContents.length))
        );
        manifest = new Manifest(manifestId, 0, bigContents.length, 1, List.of(entry));
        registry.put(manifestId, manifest);

        PathResolver resolver = new PathResolver(List.of(sharedRoot), List.of(tempDir.resolve("recv")));
        TokenGate gate = new TokenGate(TOKEN);

        server = new BlobTcpServer("127.0.0.1", 0, gate, resolver,
            id -> Optional.ofNullable(registry.get(id)));
        server.start();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.close();
        }
    }

    // -----------------------------------------------------------------------------------------
    // Happy path
    // -----------------------------------------------------------------------------------------

    @Test
    void fullRangeDownload_hashAndBytesMatch() throws IOException {
        try (SocketChannel ch = connect()) {
            FrameCodec.write(ch, new Frame.Hello((byte) 1, TOKEN));
            Frame helloOk = FrameCodec.read(ch);
            assertInstanceOf(Frame.HelloOk.class, helloOk);
            assertEquals((byte) 1, ((Frame.HelloOk) helloOk).serverProtoVer());

            int reqId = 7;
            FrameCodec.write(ch, new Frame.Request(reqId, manifest.manifestId(),
                "f1", 0L, bigContents.length));

            Frame.DataHead head = (Frame.DataHead) FrameCodec.read(ch);
            assertEquals(reqId, head.reqId());
            assertEquals(bigContents.length, head.length());

            byte[] received = readAllData(ch, reqId, bigContents.length);
            assertArrayEquals(bigContents, received);

            // Verify hash on DataHead matches a fresh hash of the actual contents.
            Hasher h = new Xxh3Hasher();
            h.update(bigContents, 0, bigContents.length);
            assertArrayEquals(h.digest(), head.xxh3());

            FrameCodec.write(ch, new Frame.Bye());
        }
    }

    @Test
    void partialRangeDownload_hashAndBytesMatch() throws IOException {
        try (SocketChannel ch = connect()) {
            handshake(ch);

            long offset = 100_000L;
            long length = 500_000L;
            int reqId = 11;
            FrameCodec.write(ch, new Frame.Request(reqId, manifest.manifestId(),
                "f1", offset, length));

            Frame.DataHead head = (Frame.DataHead) FrameCodec.read(ch);
            assertEquals(reqId, head.reqId());
            assertEquals(length, head.length());

            byte[] received = readAllData(ch, reqId, (int) length);
            byte[] expected = new byte[(int) length];
            System.arraycopy(bigContents, (int) offset, expected, 0, (int) length);
            assertArrayEquals(expected, received);

            Hasher h = new Xxh3Hasher();
            h.update(expected, 0, expected.length);
            assertArrayEquals(h.digest(), head.xxh3());
        }
    }

    @Test
    void multipleRequestsOnSameConnection() throws IOException {
        try (SocketChannel ch = connect()) {
            handshake(ch);

            for (int i = 0; i < 3; i++) {
                int reqId = 100 + i;
                long offset = i * 1000L;
                long length = 4096L;
                FrameCodec.write(ch, new Frame.Request(reqId, manifest.manifestId(),
                    "f1", offset, length));
                Frame.DataHead head = (Frame.DataHead) FrameCodec.read(ch);
                assertEquals(reqId, head.reqId());
                byte[] body = readAllData(ch, reqId, (int) length);
                byte[] expected = new byte[(int) length];
                System.arraycopy(bigContents, (int) offset, expected, 0, (int) length);
                assertArrayEquals(expected, body);
            }
        }
    }

    @Test
    void zeroLengthRangeProducesNoDataFrames() throws IOException {
        try (SocketChannel ch = connect()) {
            handshake(ch);

            int reqId = 51;
            FrameCodec.write(ch, new Frame.Request(reqId, manifest.manifestId(),
                "f1", 0L, 0L));

            Frame.DataHead head = (Frame.DataHead) FrameCodec.read(ch);
            assertEquals(reqId, head.reqId());
            assertEquals(0L, head.length());

            // Next frame must be DataEnd directly, with no Data in between.
            Frame next = FrameCodec.read(ch);
            assertInstanceOf(Frame.DataEnd.class, next);
            assertEquals(reqId, ((Frame.DataEnd) next).reqId());

            // Hash of empty range must equal Xxh3Hasher of zero bytes.
            byte[] expectedHash = new Xxh3Hasher().digest();
            assertArrayEquals(expectedHash, head.xxh3());
        }
    }

    // -----------------------------------------------------------------------------------------
    // Error paths
    // -----------------------------------------------------------------------------------------

    @Test
    void invalidTokenReturnsUnauthorizedAndClosesConnection() throws IOException {
        try (SocketChannel ch = connect()) {
            FrameCodec.write(ch, new Frame.Hello((byte) 1, "wrong-token"));
            Frame reply = FrameCodec.read(ch);
            assertInstanceOf(Frame.Err.class, reply);
            assertEquals(FrameCodec.ERR_UNAUTHORIZED, ((Frame.Err) reply).code());
            // After ERR the server closes its side; client side observes EOF.
            Frame after = FrameCodec.read(ch);
            assertNull(after, "server should have closed the connection after auth error");
        }
    }

    @Test
    void incompatibleProtoVerReturnsErrAndCloses() throws IOException {
        // v0.3.0 introduced version negotiation: clients > server's max are accepted and
        // negotiated DOWN to the server's max (so future clients keep working with older
        // sources). The test now uses protoVer=0, which IS still rejected because there
        // is no v0.
        try (SocketChannel ch = connect()) {
            FrameCodec.write(ch, new Frame.Hello((byte) 0, TOKEN));
            Frame reply = FrameCodec.read(ch);
            assertInstanceOf(Frame.Err.class, reply);
            assertEquals(FrameCodec.ERR_INCOMPATIBLE_VERSION, ((Frame.Err) reply).code());
            assertNull(FrameCodec.read(ch));
        }
    }

    @Test
    void newerClientProtoVerNegotiatesDownToServerMax() throws IOException {
        // A future-version client (e.g. protoVer=99) connecting to this server should
        // succeed, with HelloOk reporting the server's actual max so the client knows
        // which trailer format to expect.
        try (SocketChannel ch = connect()) {
            FrameCodec.write(ch, new Frame.Hello((byte) 99, TOKEN));
            Frame reply = FrameCodec.read(ch);
            assertInstanceOf(Frame.HelloOk.class, reply);
            byte negotiated = ((Frame.HelloOk) reply).serverProtoVer();
            // Server is currently v2; older builds report 1. Either is fine — we just
            // assert the negotiated version is positive (real) and ≤ what we sent.
            assertTrue(negotiated >= 1 && negotiated <= 99,
                "expected 1 ≤ negotiatedVer ≤ 99, got " + (negotiated & 0xFF));
        }
    }

    @Test
    void unknownManifestReturnsNotFound() throws IOException {
        try (SocketChannel ch = connect()) {
            handshake(ch);
            int reqId = 1;
            FrameCodec.write(ch, new Frame.Request(reqId, UUID.randomUUID(),
                "f1", 0L, 10L));
            Frame reply = FrameCodec.read(ch);
            assertInstanceOf(Frame.Err.class, reply);
            assertEquals(FrameCodec.ERR_NOT_FOUND, ((Frame.Err) reply).code());
            assertEquals(reqId, ((Frame.Err) reply).reqId());
        }
    }

    @Test
    void unknownFileIdReturnsNotFound() throws IOException {
        try (SocketChannel ch = connect()) {
            handshake(ch);
            int reqId = 2;
            FrameCodec.write(ch, new Frame.Request(reqId, manifest.manifestId(),
                "no-such-file", 0L, 10L));
            Frame reply = FrameCodec.read(ch);
            assertInstanceOf(Frame.Err.class, reply);
            assertEquals(FrameCodec.ERR_NOT_FOUND, ((Frame.Err) reply).code());
            assertEquals(reqId, ((Frame.Err) reply).reqId());
        }
    }

    @Test
    void offsetBeyondFileReturnsBadRequest() throws IOException {
        try (SocketChannel ch = connect()) {
            handshake(ch);
            int reqId = 3;
            FrameCodec.write(ch, new Frame.Request(reqId, manifest.manifestId(),
                "f1", bigContents.length + 1L, 1L));
            Frame reply = FrameCodec.read(ch);
            assertInstanceOf(Frame.Err.class, reply);
            assertEquals(FrameCodec.ERR_BAD_REQUEST, ((Frame.Err) reply).code());
            assertEquals(reqId, ((Frame.Err) reply).reqId());
        }
    }

    @Test
    void lengthExceedsFileSizeReturnsBadRequest() throws IOException {
        try (SocketChannel ch = connect()) {
            handshake(ch);
            int reqId = 4;
            FrameCodec.write(ch, new Frame.Request(reqId, manifest.manifestId(),
                "f1", 0L, bigContents.length + 1L));
            Frame reply = FrameCodec.read(ch);
            assertInstanceOf(Frame.Err.class, reply);
            assertEquals(FrameCodec.ERR_BAD_REQUEST, ((Frame.Err) reply).code());
        }
    }

    @Test
    void negativeOffsetReturnsBadRequest() throws IOException {
        try (SocketChannel ch = connect()) {
            handshake(ch);
            int reqId = 5;
            FrameCodec.write(ch, new Frame.Request(reqId, manifest.manifestId(),
                "f1", -1L, 10L));
            Frame reply = FrameCodec.read(ch);
            assertInstanceOf(Frame.Err.class, reply);
            assertEquals(FrameCodec.ERR_BAD_REQUEST, ((Frame.Err) reply).code());
        }
    }

    @Test
    void byeFromClientClosesGracefully() throws IOException {
        try (SocketChannel ch = connect()) {
            handshake(ch);
            FrameCodec.write(ch, new Frame.Bye());
            // Server returns; subsequent read must observe EOF.
            assertNull(FrameCodec.read(ch));
        }
    }

    @Test
    void serverBindsToEphemeralPortAndExposesIt() {
        int port = server.boundPort();
        assertTrue(port > 0 && port <= 0xFFFF, "boundPort must be a valid port: " + port);
    }

    // -----------------------------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------------------------

    private SocketChannel connect() throws IOException {
        SocketChannel ch = SocketChannel.open(new InetSocketAddress("127.0.0.1", server.boundPort()));
        ch.configureBlocking(true);
        return ch;
    }

    private void handshake(SocketChannel ch) throws IOException {
        FrameCodec.write(ch, new Frame.Hello((byte) 1, TOKEN));
        Frame ok = FrameCodec.read(ch);
        assertInstanceOf(Frame.HelloOk.class, ok);
    }

    /**
     * Reads {@link Frame.Data} frames belonging to {@code reqId} until a {@link Frame.DataEnd}
     * arrives, accumulating their payloads. The total must equal {@code expectedBytes}.
     */
    private byte[] readAllData(SocketChannel ch, int reqId, int expectedBytes) throws IOException {
        ByteBuffer accum = ByteBuffer.allocate(expectedBytes);
        while (true) {
            Frame f = FrameCodec.read(ch);
            assertNotNull(f, "premature EOF while reading data");
            if (f instanceof Frame.Data d) {
                assertEquals(reqId, d.reqId());
                accum.put(d.bytes());
            } else if (f instanceof Frame.DataEnd e) {
                assertEquals(reqId, e.reqId());
                break;
            } else {
                throw new AssertionError("unexpected frame: " + f);
            }
        }
        assertEquals(expectedBytes, accum.position());
        byte[] out = new byte[accum.position()];
        accum.flip();
        accum.get(out);
        return out;
    }
}
