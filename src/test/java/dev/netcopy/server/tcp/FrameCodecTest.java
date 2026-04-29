package dev.netcopy.server.tcp;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FrameCodecTest {

    // -----------------------------------------------------------------------------------------
    // Round-trip
    // -----------------------------------------------------------------------------------------

    @Test
    void roundTripHello() throws IOException {
        Frame.Hello sent = new Frame.Hello((byte) 1, "github_pat_xxx");
        Frame.Hello got = (Frame.Hello) writeAndRead(sent);
        assertEquals(sent.protoVer(), got.protoVer());
        assertEquals(sent.token(), got.token());
        assertEquals((byte) 0x01, got.type());
    }

    @Test
    void roundTripHelloEmptyToken() throws IOException {
        Frame.Hello sent = new Frame.Hello((byte) 1, "");
        Frame.Hello got = (Frame.Hello) writeAndRead(sent);
        assertEquals("", got.token());
    }

    @Test
    void roundTripHelloOk() throws IOException {
        Frame.HelloOk sent = new Frame.HelloOk((byte) 1);
        Frame.HelloOk got = (Frame.HelloOk) writeAndRead(sent);
        assertEquals(sent.serverProtoVer(), got.serverProtoVer());
        assertEquals((byte) 0x02, got.type());
    }

    @Test
    void roundTripRequest() throws IOException {
        UUID id = UUID.fromString("9f6a2c8e-1111-2222-3333-444455556666");
        Frame.Request sent = new Frame.Request(42, id, "f1", 0L, 33554432L);
        Frame.Request got = (Frame.Request) writeAndRead(sent);
        assertEquals(sent.reqId(), got.reqId());
        assertEquals(sent.manifestId(), got.manifestId());
        assertEquals(sent.fileId(), got.fileId());
        assertEquals(sent.offset(), got.offset());
        assertEquals(sent.length(), got.length());
        assertEquals((byte) 0x03, got.type());
    }

    @Test
    void roundTripRequestEmptyFileId() throws IOException {
        UUID id = UUID.randomUUID();
        Frame.Request sent = new Frame.Request(0, id, "", 0L, 0L);
        Frame.Request got = (Frame.Request) writeAndRead(sent);
        assertEquals("", got.fileId());
        assertEquals(id, got.manifestId());
    }

    @Test
    void roundTripRequestNonAsciiFileId() throws IOException {
        UUID id = UUID.randomUUID();
        String fileId = "файл/большой_фильм.mkv";
        Frame.Request sent = new Frame.Request(7, id, fileId, 1L << 30, 1024);
        Frame.Request got = (Frame.Request) writeAndRead(sent);
        assertEquals(fileId, got.fileId());
        assertEquals(1L << 30, got.offset());
    }

    @Test
    void roundTripDataHead() throws IOException {
        byte[] xxh = new byte[16];
        for (int i = 0; i < 16; i++) xxh[i] = (byte) (i * 17);
        Frame.DataHead sent = new Frame.DataHead(99, 33554432L, xxh);
        Frame.DataHead got = (Frame.DataHead) writeAndRead(sent);
        assertEquals(sent.reqId(), got.reqId());
        assertEquals(sent.length(), got.length());
        assertArrayEquals(sent.xxh3(), got.xxh3());
        assertEquals((byte) 0x04, got.type());
    }

    @Test
    void roundTripDataSmall() throws IOException {
        byte[] body = new byte[256];
        for (int i = 0; i < body.length; i++) body[i] = (byte) (i & 0xFF);
        Frame.Data sent = new Frame.Data(5, body);
        Frame.Data got = (Frame.Data) writeAndRead(sent);
        assertEquals(5, got.reqId());
        assertArrayEquals(body, got.bytes());
        assertEquals((byte) 0x05, got.type());
    }

    @Test
    void roundTripDataEmptyBody() throws IOException {
        Frame.Data sent = new Frame.Data(11, new byte[0]);
        Frame.Data got = (Frame.Data) writeAndRead(sent);
        assertEquals(11, got.reqId());
        assertArrayEquals(new byte[0], got.bytes());
    }

    @Test
    void roundTripDataOneMegabyte() throws IOException {
        // Largest legal DATA: payload (4 reqId + body) == 1 MB → body == 1 MB - 4.
        byte[] body = new byte[FrameCodec.MAX_DATA_PAYLOAD - 4];
        // Fill with a deterministic pattern to detect any corruption.
        for (int i = 0; i < body.length; i++) {
            body[i] = (byte) ((i * 31) & 0xFF);
        }
        Frame.Data sent = new Frame.Data(123, body);
        Frame.Data got = (Frame.Data) writeAndRead(sent);
        assertEquals(123, got.reqId());
        assertArrayEquals(body, got.bytes());
    }

    @Test
    void roundTripDataEnd() throws IOException {
        Frame.DataEnd sent = new Frame.DataEnd(77);
        Frame.DataEnd got = (Frame.DataEnd) writeAndRead(sent);
        assertEquals(77, got.reqId());
        assertEquals((byte) 0x06, got.type());
    }

    @Test
    void roundTripErr() throws IOException {
        Frame.Err sent = new Frame.Err(13, FrameCodec.ERR_NOT_FOUND, "manifest not found");
        Frame.Err got = (Frame.Err) writeAndRead(sent);
        assertEquals(13, got.reqId());
        assertEquals(FrameCodec.ERR_NOT_FOUND, got.code());
        assertEquals("manifest not found", got.message());
        assertEquals((byte) 0x07, got.type());
    }

    @Test
    void roundTripErrNonAsciiMessage() throws IOException {
        String msg = "ошибка: файл не найден 🚀"; // includes a rocket emoji surrogate pair
        Frame.Err sent = new Frame.Err(0, FrameCodec.ERR_INTERNAL, msg);
        Frame.Err got = (Frame.Err) writeAndRead(sent);
        assertEquals(msg, got.message());
        assertEquals(FrameCodec.ERR_INTERNAL, got.code());
    }

    @Test
    void roundTripErrEmptyMessage() throws IOException {
        Frame.Err sent = new Frame.Err(0, FrameCodec.ERR_BAD_REQUEST, "");
        Frame.Err got = (Frame.Err) writeAndRead(sent);
        assertEquals("", got.message());
    }

    @Test
    void roundTripBye() throws IOException {
        Frame got = writeAndRead(new Frame.Bye());
        assertInstanceOf(Frame.Bye.class, got);
        assertEquals((byte) 0x08, got.type());
    }

    @Test
    void multipleFramesBackToBack() throws IOException {
        // Encode three frames in one stream and decode them in order.
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        WritableByteChannel wc = Channels.newChannel(out);
        FrameCodec.write(wc, new Frame.Hello((byte) 1, "tok"));
        FrameCodec.write(wc, new Frame.HelloOk((byte) 1));
        FrameCodec.write(wc, new Frame.Bye());

        ReadableByteChannel rc = Channels.newChannel(new ByteArrayInputStream(out.toByteArray()));
        assertInstanceOf(Frame.Hello.class, FrameCodec.read(rc));
        assertInstanceOf(Frame.HelloOk.class, FrameCodec.read(rc));
        assertInstanceOf(Frame.Bye.class, FrameCodec.read(rc));
        assertNull(FrameCodec.read(rc), "EOF on empty stream must return null");
    }

    // -----------------------------------------------------------------------------------------
    // Wire format spot-checks (validate the frozen byte layout)
    // -----------------------------------------------------------------------------------------

    @Test
    void byeWireFormat() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        FrameCodec.write(Channels.newChannel(out), new Frame.Bye());
        // payloadLen = 0, type = 0x08
        assertArrayEquals(new byte[]{0, 0, 0, 0, 0x08}, out.toByteArray());
    }

    @Test
    void helloWireFormat() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        FrameCodec.write(Channels.newChannel(out), new Frame.Hello((byte) 1, "ab"));
        byte[] bytes = out.toByteArray();
        // payloadLen = 1 (protoVer) + 2 (tokenLen) + 2 (token) = 5
        assertEquals(0x00, bytes[0]);
        assertEquals(0x00, bytes[1]);
        assertEquals(0x00, bytes[2]);
        assertEquals(0x05, bytes[3]);
        assertEquals(0x01, bytes[4]); // type
        assertEquals(0x01, bytes[5]); // protoVer
        assertEquals(0x00, bytes[6]); // tokenLen high
        assertEquals(0x02, bytes[7]); // tokenLen low
        assertEquals('a', bytes[8]);
        assertEquals('b', bytes[9]);
        assertEquals(10, bytes.length);
    }

    // -----------------------------------------------------------------------------------------
    // Negative — encode side
    // -----------------------------------------------------------------------------------------

    @Test
    void encodeDataExceedingLimitThrows() {
        byte[] tooBig = new byte[FrameCodec.MAX_DATA_PAYLOAD]; // payload would be 4 + 1 MB > 1 MB
        IOException ex = assertThrows(IOException.class,
            () -> FrameCodec.write(Channels.newChannel(new ByteArrayOutputStream()),
                new Frame.Data(0, tooBig)));
        assertTrue(ex.getMessage().contains("frame too large"), ex.getMessage());
    }

    @Test
    void encodeDataHeadXxh3WrongLengthThrows() {
        IOException ex = assertThrows(IOException.class,
            () -> FrameCodec.write(Channels.newChannel(new ByteArrayOutputStream()),
                new Frame.DataHead(0, 1L, new byte[8])));
        assertTrue(ex.getMessage().contains("xxh3"), ex.getMessage());
    }

    @Test
    void encodeRequestNullManifestThrows() {
        assertThrows(IOException.class,
            () -> FrameCodec.write(Channels.newChannel(new ByteArrayOutputStream()),
                new Frame.Request(0, null, "f", 0, 0)));
    }

    // -----------------------------------------------------------------------------------------
    // Negative — decode side
    // -----------------------------------------------------------------------------------------

    @Test
    void decodeNegativeLengthThrows() {
        ByteBuffer buf = ByteBuffer.allocate(5);
        buf.putInt(-1);
        buf.put((byte) 0x08);
        ReadableByteChannel ch = Channels.newChannel(new ByteArrayInputStream(buf.array()));
        IOException ex = assertThrows(IOException.class, () -> FrameCodec.read(ch));
        assertTrue(ex.getMessage().contains("negative"), ex.getMessage());
    }

    @Test
    void decodeOversizedNonDataThrows() {
        ByteBuffer buf = ByteBuffer.allocate(5);
        buf.putInt(FrameCodec.MAX_OTHER_PAYLOAD + 1);
        buf.put(FrameCodec.TYPE_HELLO); // non-DATA, 64 KB cap
        ReadableByteChannel ch = Channels.newChannel(new ByteArrayInputStream(buf.array()));
        IOException ex = assertThrows(IOException.class, () -> FrameCodec.read(ch));
        assertTrue(ex.getMessage().contains("frame too large"), ex.getMessage());
    }

    @Test
    void decodeOversizedDataThrows() {
        ByteBuffer buf = ByteBuffer.allocate(5);
        buf.putInt(FrameCodec.MAX_DATA_PAYLOAD + 1);
        buf.put(FrameCodec.TYPE_DATA);
        ReadableByteChannel ch = Channels.newChannel(new ByteArrayInputStream(buf.array()));
        IOException ex = assertThrows(IOException.class, () -> FrameCodec.read(ch));
        assertTrue(ex.getMessage().contains("frame too large"), ex.getMessage());
    }

    @Test
    void decodeUnknownTypeThrows() {
        // Build a minimal valid header for an unknown type, with empty payload.
        ByteBuffer buf = ByteBuffer.allocate(5);
        buf.putInt(0);
        buf.put((byte) 0x7F);
        ReadableByteChannel ch = Channels.newChannel(new ByteArrayInputStream(buf.array()));
        IOException ex = assertThrows(IOException.class, () -> FrameCodec.read(ch));
        assertTrue(ex.getMessage().contains("unknown frame type"), ex.getMessage());
    }

    @Test
    void decodePartialHeaderThrowsEofException() {
        // Only 4 bytes available; need 5 for a full header.
        byte[] truncated = new byte[]{0, 0, 0, 0};
        ReadableByteChannel ch = Channels.newChannel(new ByteArrayInputStream(truncated));
        assertThrows(EOFException.class, () -> FrameCodec.read(ch));
    }

    @Test
    void decodePartialPayloadThrowsEofException() throws IOException {
        // Build a HELLO frame that declares 5 bytes of payload but only supply 2.
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        FrameCodec.write(Channels.newChannel(out), new Frame.Hello((byte) 1, "ab"));
        byte[] full = out.toByteArray();
        // Truncate after header + 2 payload bytes (full has 10 bytes total).
        byte[] truncated = Arrays.copyOf(full, 7);
        ReadableByteChannel ch = Channels.newChannel(new ByteArrayInputStream(truncated));
        assertThrows(EOFException.class, () -> FrameCodec.read(ch));
    }

    @Test
    void decodeReturnsNullOnCleanEof() throws IOException {
        ReadableByteChannel ch = Channels.newChannel(new ByteArrayInputStream(new byte[0]));
        assertNull(FrameCodec.read(ch));
    }

    @Test
    void decodeHelloOkWithWrongPayloadLengthThrows() {
        // Hand-craft a HELLO_OK frame with payloadLen=2 (must be 1).
        ByteBuffer buf = ByteBuffer.allocate(7);
        buf.putInt(2);
        buf.put(FrameCodec.TYPE_HELLO_OK);
        buf.put((byte) 1);
        buf.put((byte) 2);
        ReadableByteChannel ch = Channels.newChannel(new ByteArrayInputStream(buf.array()));
        assertThrows(IOException.class, () -> FrameCodec.read(ch));
    }

    @Test
    void decodeRequestWithFileIdLenMismatchThrows() {
        // Build a REQUEST manually with declared fileIdLen=10 but only 0 bytes of fileId.
        // payloadLen = 38 (so no fileId bytes); declared fileIdLen=10.
        ByteBuffer buf = ByteBuffer.allocate(5 + 38);
        buf.putInt(38);
        buf.put(FrameCodec.TYPE_REQUEST);
        buf.putInt(0);              // reqId
        buf.putLong(0L);            // manifest msb
        buf.putLong(0L);            // manifest lsb
        buf.putShort((short) 10);   // fileIdLen = 10 — inconsistent with payload size
        buf.putLong(0L);            // offset
        buf.putLong(0L);            // length
        ReadableByteChannel ch = Channels.newChannel(new ByteArrayInputStream(buf.array()));
        assertThrows(IOException.class, () -> FrameCodec.read(ch));
    }

    // -----------------------------------------------------------------------------------------
    // readFully helper
    // -----------------------------------------------------------------------------------------

    @Test
    void readFullyEofMidwayThrows() {
        byte[] src = new byte[]{1, 2, 3};
        ReadableByteChannel ch = Channels.newChannel(new ByteArrayInputStream(src));
        ByteBuffer buf = ByteBuffer.allocate(10);
        assertThrows(EOFException.class, () -> FrameCodec.readFully(ch, buf));
    }

    @Test
    void readFullyHandlesShortReads() throws IOException {
        // Wrap a channel that returns 1 byte at a time to exercise the read-loop.
        byte[] src = "hello".getBytes(StandardCharsets.UTF_8);
        ReadableByteChannel ch = new ReadableByteChannel() {
            int pos = 0;
            boolean open = true;
            @Override public int read(ByteBuffer dst) {
                if (pos >= src.length) return -1;
                dst.put(src[pos++]);
                return 1;
            }
            @Override public boolean isOpen() { return open; }
            @Override public void close() { open = false; }
        };
        ByteBuffer buf = ByteBuffer.allocate(src.length);
        FrameCodec.readFully(ch, buf);
        buf.flip();
        byte[] got = new byte[buf.remaining()];
        buf.get(got);
        assertArrayEquals(src, got);
    }

    @Test
    void errorCodeConstants() {
        // Pin the public values: third-party code relies on them.
        assertEquals(1001, FrameCodec.ERR_INCOMPATIBLE_VERSION);
        assertEquals(1002, FrameCodec.ERR_UNAUTHORIZED);
        assertEquals(1010, FrameCodec.ERR_NOT_FOUND);
        assertEquals(1020, FrameCodec.ERR_BAD_REQUEST);
        assertEquals(1500, FrameCodec.ERR_INTERNAL);
    }

    // -----------------------------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------------------------

    private static Frame writeAndRead(Frame in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        FrameCodec.write(Channels.newChannel(out), in);
        ReadableByteChannel rc = Channels.newChannel(new ByteArrayInputStream(out.toByteArray()));
        Frame back = FrameCodec.read(rc);
        assertNotNull(back, "decode returned null");
        assertNull(FrameCodec.read(rc), "stream must be at EOF after one frame");
        return back;
    }
}
