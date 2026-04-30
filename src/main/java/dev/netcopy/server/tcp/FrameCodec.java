package dev.netcopy.server.tcp;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * Stateless encoder/decoder for {@link Frame} on top of {@link ReadableByteChannel}/
 * {@link WritableByteChannel}. All multi-byte integers are big-endian; all strings are UTF-8;
 * UUIDs are 16 bytes raw ({@code mostSig} BE + {@code leastSig} BE).
 *
 * <p>Frame layout: {@code [length:u32 BE][type:u8][payload]}. {@code length} is the payload size
 * and excludes the 5-byte header.
 *
 * <p>Bounds: {@link #MAX_DATA_PAYLOAD} for {@link Frame.Data}, {@link #MAX_OTHER_PAYLOAD} for the
 * remaining frame types. Exceeding the limit raises {@link IOException}.
 */
public final class FrameCodec {

    /** Maximum payload size for non-DATA frames. */
    public static final int MAX_OTHER_PAYLOAD = 64 * 1024;
    /** Maximum payload size for {@link Frame.Data} frames. */
    public static final int MAX_DATA_PAYLOAD = 1024 * 1024;

    /** Frame header length in bytes ({@code length:u32 + type:u8}). */
    public static final int HEADER_SIZE = 5;

    // Wire type tags — kept package-private for tests; numeric values are part of the contract.
    static final byte TYPE_HELLO     = 0x01;
    static final byte TYPE_HELLO_OK  = 0x02;
    static final byte TYPE_REQUEST   = 0x03;
    static final byte TYPE_DATA_HEAD = 0x04;
    static final byte TYPE_DATA      = 0x05;
    static final byte TYPE_DATA_END  = 0x06;
    static final byte TYPE_ERR       = 0x07;
    static final byte TYPE_BYE       = 0x08;
    /** v2-only: end-of-stream carrying the per-request XXH3 hash. */
    static final byte TYPE_DATA_END_V2 = 0x09;

    // Error codes returned in Frame.Err.
    public static final int ERR_INCOMPATIBLE_VERSION = 1001;
    public static final int ERR_UNAUTHORIZED         = 1002;
    public static final int ERR_NOT_FOUND            = 1010;
    public static final int ERR_BAD_REQUEST          = 1020;
    public static final int ERR_INTERNAL             = 1500;

    private FrameCodec() {}

    // ---------------------------------------------------------------------------------------
    // Encode
    // ---------------------------------------------------------------------------------------

    /**
     * Writes {@code frame} to {@code ch}. For {@link Frame.Data} the payload is written without
     * being copied into a single combined buffer: header in one buffer, payload bytes in another.
     */
    public static void write(WritableByteChannel ch, Frame frame) throws IOException {
        switch (frame) {
            case Frame.Hello h     -> writeHello(ch, h);
            case Frame.HelloOk h   -> writeHelloOk(ch, h);
            case Frame.Request r   -> writeRequest(ch, r);
            case Frame.DataHead d  -> writeDataHead(ch, d);
            case Frame.Data d      -> writeData(ch, d);
            case Frame.DataEnd d   -> writeDataEnd(ch, d);
            case Frame.DataEndV2 d -> writeDataEndV2(ch, d);
            case Frame.Err e       -> writeErr(ch, e);
            case Frame.Bye _       -> writeBye(ch);
        }
    }

    private static void writeHello(WritableByteChannel ch, Frame.Hello f) throws IOException {
        byte[] tokenBytes = f.token() == null ? new byte[0] : f.token().getBytes(StandardCharsets.UTF_8);
        if (tokenBytes.length > 0xFFFF) {
            throw new IOException("token too long: " + tokenBytes.length);
        }
        int payloadLen = 1 + 2 + tokenBytes.length;
        ensureWithinLimit(payloadLen, TYPE_HELLO);
        ByteBuffer buf = newBuffer(HEADER_SIZE + payloadLen);
        putHeader(buf, payloadLen, TYPE_HELLO);
        buf.put(f.protoVer());
        buf.putShort((short) tokenBytes.length);
        buf.put(tokenBytes);
        buf.flip();
        writeFully(ch, buf);
    }

    private static void writeHelloOk(WritableByteChannel ch, Frame.HelloOk f) throws IOException {
        int payloadLen = 1;
        ensureWithinLimit(payloadLen, TYPE_HELLO_OK);
        ByteBuffer buf = newBuffer(HEADER_SIZE + payloadLen);
        putHeader(buf, payloadLen, TYPE_HELLO_OK);
        buf.put(f.serverProtoVer());
        buf.flip();
        writeFully(ch, buf);
    }

    private static void writeRequest(WritableByteChannel ch, Frame.Request f) throws IOException {
        if (f.manifestId() == null) {
            throw new IOException("manifestId must not be null");
        }
        byte[] fileIdBytes = f.fileId() == null ? new byte[0] : f.fileId().getBytes(StandardCharsets.UTF_8);
        if (fileIdBytes.length > 0xFFFF) {
            throw new IOException("fileId too long: " + fileIdBytes.length);
        }
        int payloadLen = 4 + 16 + 2 + fileIdBytes.length + 8 + 8;
        ensureWithinLimit(payloadLen, TYPE_REQUEST);
        ByteBuffer buf = newBuffer(HEADER_SIZE + payloadLen);
        putHeader(buf, payloadLen, TYPE_REQUEST);
        buf.putInt(f.reqId());
        buf.putLong(f.manifestId().getMostSignificantBits());
        buf.putLong(f.manifestId().getLeastSignificantBits());
        buf.putShort((short) fileIdBytes.length);
        buf.put(fileIdBytes);
        buf.putLong(f.offset());
        buf.putLong(f.length());
        buf.flip();
        writeFully(ch, buf);
    }

    private static void writeDataHead(WritableByteChannel ch, Frame.DataHead f) throws IOException {
        if (f.xxh3() == null || f.xxh3().length != 16) {
            throw new IOException("xxh3 must be 16 bytes");
        }
        int payloadLen = 4 + 8 + 16;
        ensureWithinLimit(payloadLen, TYPE_DATA_HEAD);
        ByteBuffer buf = newBuffer(HEADER_SIZE + payloadLen);
        putHeader(buf, payloadLen, TYPE_DATA_HEAD);
        buf.putInt(f.reqId());
        buf.putLong(f.length());
        buf.put(f.xxh3());
        buf.flip();
        writeFully(ch, buf);
    }

    private static void writeData(WritableByteChannel ch, Frame.Data f) throws IOException {
        byte[] payload = f.bytes() == null ? new byte[0] : f.bytes();
        long payloadLenLong = 4L + payload.length;
        if (payloadLenLong > MAX_DATA_PAYLOAD) {
            throw new IOException("frame too large: " + payloadLenLong + ", type=" + TYPE_DATA);
        }
        int payloadLen = (int) payloadLenLong;
        // Header + reqId in one buffer, payload bytes in a separate buffer — avoids copying large
        // DATA payloads through an intermediate combined buffer.
        ByteBuffer header = newBuffer(HEADER_SIZE + 4);
        putHeader(header, payloadLen, TYPE_DATA);
        header.putInt(f.reqId());
        header.flip();
        writeFully(ch, header);
        if (payload.length > 0) {
            ByteBuffer body = ByteBuffer.wrap(payload);
            writeFully(ch, body);
        }
    }

    private static void writeDataEnd(WritableByteChannel ch, Frame.DataEnd f) throws IOException {
        int payloadLen = 4;
        ensureWithinLimit(payloadLen, TYPE_DATA_END);
        ByteBuffer buf = newBuffer(HEADER_SIZE + payloadLen);
        putHeader(buf, payloadLen, TYPE_DATA_END);
        buf.putInt(f.reqId());
        buf.flip();
        writeFully(ch, buf);
    }

    private static void writeDataEndV2(WritableByteChannel ch, Frame.DataEndV2 f) throws IOException {
        if (f.xxh3() == null || f.xxh3().length != 16) {
            throw new IOException("DataEndV2 xxh3 must be 16 bytes");
        }
        int payloadLen = 4 + 16;
        ensureWithinLimit(payloadLen, TYPE_DATA_END_V2);
        ByteBuffer buf = newBuffer(HEADER_SIZE + payloadLen);
        putHeader(buf, payloadLen, TYPE_DATA_END_V2);
        buf.putInt(f.reqId());
        buf.put(f.xxh3());
        buf.flip();
        writeFully(ch, buf);
    }

    private static void writeErr(WritableByteChannel ch, Frame.Err f) throws IOException {
        if ((f.code() & 0xFFFF0000) != 0) {
            throw new IOException("err code out of u16 range: " + f.code());
        }
        byte[] msgBytes = f.message() == null ? new byte[0] : f.message().getBytes(StandardCharsets.UTF_8);
        if (msgBytes.length > 0xFFFF) {
            throw new IOException("err message too long: " + msgBytes.length);
        }
        int payloadLen = 4 + 2 + 2 + msgBytes.length;
        ensureWithinLimit(payloadLen, TYPE_ERR);
        ByteBuffer buf = newBuffer(HEADER_SIZE + payloadLen);
        putHeader(buf, payloadLen, TYPE_ERR);
        buf.putInt(f.reqId());
        buf.putShort((short) f.code());
        buf.putShort((short) msgBytes.length);
        buf.put(msgBytes);
        buf.flip();
        writeFully(ch, buf);
    }

    private static void writeBye(WritableByteChannel ch) throws IOException {
        ByteBuffer buf = newBuffer(HEADER_SIZE);
        putHeader(buf, 0, TYPE_BYE);
        buf.flip();
        writeFully(ch, buf);
    }

    private static ByteBuffer newBuffer(int capacity) {
        return ByteBuffer.allocate(capacity).order(ByteOrder.BIG_ENDIAN);
    }

    private static void putHeader(ByteBuffer buf, int payloadLen, byte type) {
        buf.putInt(payloadLen);
        buf.put(type);
    }

    private static void ensureWithinLimit(int payloadLen, byte type) throws IOException {
        int limit = (type == TYPE_DATA) ? MAX_DATA_PAYLOAD : MAX_OTHER_PAYLOAD;
        if (payloadLen > limit) {
            throw new IOException("frame too large: " + payloadLen + ", type=" + (type & 0xFF));
        }
    }

    private static void writeFully(WritableByteChannel ch, ByteBuffer buf) throws IOException {
        while (buf.hasRemaining()) {
            int n = ch.write(buf);
            if (n < 0) {
                throw new EOFException("channel closed during write");
            }
        }
    }

    // ---------------------------------------------------------------------------------------
    // Decode
    // ---------------------------------------------------------------------------------------

    /**
     * Reads exactly one frame from {@code ch}. Returns {@code null} if the channel is at EOF
     * before any byte of the frame has been read; throws {@link EOFException} on a partial frame
     * (header or payload).
     */
    public static Frame read(ReadableByteChannel ch) throws IOException {
        ByteBuffer header = ByteBuffer.allocate(HEADER_SIZE).order(ByteOrder.BIG_ENDIAN);
        int firstRead = ch.read(header);
        if (firstRead < 0) {
            return null;
        }
        // Drain remaining header bytes; EOF mid-header is an error.
        while (header.hasRemaining()) {
            int n = ch.read(header);
            if (n < 0) {
                throw new EOFException("EOF in frame header after " + header.position() + " bytes");
            }
        }
        header.flip();
        int payloadLen = header.getInt();
        byte type = header.get();

        if (payloadLen < 0) {
            throw new IOException("negative frame length: " + payloadLen);
        }
        int limit = (type == TYPE_DATA) ? MAX_DATA_PAYLOAD : MAX_OTHER_PAYLOAD;
        if (payloadLen > limit) {
            throw new IOException("frame too large: " + payloadLen + ", type=" + (type & 0xFF));
        }

        ByteBuffer payload = ByteBuffer.allocate(payloadLen).order(ByteOrder.BIG_ENDIAN);
        readFully(ch, payload);
        payload.flip();

        return switch (type) {
            case TYPE_HELLO       -> decodeHello(payload, payloadLen);
            case TYPE_HELLO_OK    -> decodeHelloOk(payload, payloadLen);
            case TYPE_REQUEST     -> decodeRequest(payload, payloadLen);
            case TYPE_DATA_HEAD   -> decodeDataHead(payload, payloadLen);
            case TYPE_DATA        -> decodeData(payload, payloadLen);
            case TYPE_DATA_END    -> decodeDataEnd(payload, payloadLen);
            case TYPE_DATA_END_V2 -> decodeDataEndV2(payload, payloadLen);
            case TYPE_ERR         -> decodeErr(payload, payloadLen);
            case TYPE_BYE         -> decodeBye(payloadLen);
            default               -> throw new IOException("unknown frame type: " + (type & 0xFF));
        };
    }

    private static Frame.Hello decodeHello(ByteBuffer p, int payloadLen) throws IOException {
        if (payloadLen < 3) {
            throw new IOException("HELLO payload too short: " + payloadLen);
        }
        byte protoVer = p.get();
        int tokenLen = Short.toUnsignedInt(p.getShort());
        if (tokenLen != payloadLen - 3) {
            throw new IOException("HELLO tokenLen mismatch: declared=" + tokenLen
                + ", remaining=" + (payloadLen - 3));
        }
        byte[] tokenBytes = new byte[tokenLen];
        p.get(tokenBytes);
        return new Frame.Hello(protoVer, new String(tokenBytes, StandardCharsets.UTF_8));
    }

    private static Frame.HelloOk decodeHelloOk(ByteBuffer p, int payloadLen) throws IOException {
        if (payloadLen != 1) {
            throw new IOException("HELLO_OK payload must be 1 byte, got " + payloadLen);
        }
        return new Frame.HelloOk(p.get());
    }

    private static Frame.Request decodeRequest(ByteBuffer p, int payloadLen) throws IOException {
        // 4 + 16 + 2 + fileIdLen + 8 + 8 = 38 + fileIdLen
        if (payloadLen < 38) {
            throw new IOException("REQUEST payload too short: " + payloadLen);
        }
        int reqId = p.getInt();
        long msb = p.getLong();
        long lsb = p.getLong();
        UUID manifestId = new UUID(msb, lsb);
        int fileIdLen = Short.toUnsignedInt(p.getShort());
        if (payloadLen != 38 + fileIdLen) {
            throw new IOException("REQUEST fileIdLen mismatch: declared=" + fileIdLen
                + ", payload=" + payloadLen);
        }
        byte[] fileIdBytes = new byte[fileIdLen];
        p.get(fileIdBytes);
        long offset = p.getLong();
        long length = p.getLong();
        return new Frame.Request(reqId, manifestId,
            new String(fileIdBytes, StandardCharsets.UTF_8), offset, length);
    }

    private static Frame.DataHead decodeDataHead(ByteBuffer p, int payloadLen) throws IOException {
        if (payloadLen != 4 + 8 + 16) {
            throw new IOException("DATA_HEAD payload must be 28 bytes, got " + payloadLen);
        }
        int reqId = p.getInt();
        long length = p.getLong();
        byte[] xxh3 = new byte[16];
        p.get(xxh3);
        return new Frame.DataHead(reqId, length, xxh3);
    }

    private static Frame.Data decodeData(ByteBuffer p, int payloadLen) throws IOException {
        if (payloadLen < 4) {
            throw new IOException("DATA payload too short: " + payloadLen);
        }
        int reqId = p.getInt();
        byte[] body = new byte[payloadLen - 4];
        p.get(body);
        return new Frame.Data(reqId, body);
    }

    private static Frame.DataEnd decodeDataEnd(ByteBuffer p, int payloadLen) throws IOException {
        if (payloadLen != 4) {
            throw new IOException("DATA_END payload must be 4 bytes, got " + payloadLen);
        }
        return new Frame.DataEnd(p.getInt());
    }

    private static Frame.DataEndV2 decodeDataEndV2(ByteBuffer p, int payloadLen) throws IOException {
        if (payloadLen != 4 + 16) {
            throw new IOException("DATA_END_V2 payload must be 20 bytes, got " + payloadLen);
        }
        int reqId = p.getInt();
        byte[] xxh3 = new byte[16];
        p.get(xxh3);
        return new Frame.DataEndV2(reqId, xxh3);
    }

    private static Frame.Err decodeErr(ByteBuffer p, int payloadLen) throws IOException {
        if (payloadLen < 8) {
            throw new IOException("ERR payload too short: " + payloadLen);
        }
        int reqId = p.getInt();
        int code = Short.toUnsignedInt(p.getShort());
        int msgLen = Short.toUnsignedInt(p.getShort());
        if (payloadLen != 8 + msgLen) {
            throw new IOException("ERR messageLen mismatch: declared=" + msgLen
                + ", payload=" + payloadLen);
        }
        byte[] msgBytes = new byte[msgLen];
        p.get(msgBytes);
        return new Frame.Err(reqId, code, new String(msgBytes, StandardCharsets.UTF_8));
    }

    private static Frame.Bye decodeBye(int payloadLen) throws IOException {
        if (payloadLen != 0) {
            throw new IOException("BYE must have empty payload, got " + payloadLen);
        }
        return new Frame.Bye();
    }

    /**
     * Reads bytes from {@code ch} into {@code buf} until {@code buf} has no remaining capacity.
     * Throws {@link EOFException} if the channel reaches EOF before {@code buf} is full.
     */
    static void readFully(ReadableByteChannel ch, ByteBuffer buf) throws IOException {
        while (buf.hasRemaining()) {
            int n = ch.read(buf);
            if (n < 0) {
                throw new EOFException("EOF after " + buf.position() + "/" + buf.limit() + " bytes");
            }
        }
    }
}
