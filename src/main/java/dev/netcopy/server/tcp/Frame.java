package dev.netcopy.server.tcp;

import java.util.UUID;

/**
 * Sealed type hierarchy describing every TCP data-plane frame.
 *
 * <p>Wire layout: {@code [length:u32 BE][type:u8][payload]}, where {@code length} is the size of
 * the payload (i.e. it does not include the 5-byte header). Encoding/decoding is performed by
 * {@link FrameCodec}.
 *
 * <p>The fixed set of permitted records is part of the frozen contract — see
 * {@code tasks/contracts/interfaces.md} (section {@code server/tcp/Frame}).
 */
public sealed interface Frame
    permits Frame.Hello, Frame.HelloOk, Frame.Request,
            Frame.DataHead, Frame.Data, Frame.DataEnd, Frame.DataEndV2,
            Frame.Err, Frame.Bye {

    /** Wire-level type tag (1 byte). */
    byte type();

    /** Client → server greeting. {@code protoVer} is the protocol version the client speaks. */
    record Hello(byte protoVer, String token) implements Frame {
        @Override public byte type() { return 0x01; }
    }

    /** Server → client acknowledgement. {@code serverProtoVer} is the version the server agreed on. */
    record HelloOk(byte serverProtoVer) implements Frame {
        @Override public byte type() { return 0x02; }
    }

    /** Client → server: request a byte range of {@code fileId} from {@code manifestId}. */
    record Request(int reqId, UUID manifestId, String fileId, long offset, long length) implements Frame {
        @Override public byte type() { return 0x03; }
    }

    /**
     * Server → client: prelude of a streamed response. {@code length} is the total size of the
     * upcoming {@link Data} frames for {@code reqId}; {@code xxh3} is the 16-byte xxh3-128 hash of
     * the full byte stream.
     */
    record DataHead(int reqId, long length, byte[] xxh3) implements Frame {
        @Override public byte type() { return 0x04; }
    }

    /** Server → client: one chunk of bytes belonging to {@code reqId}. */
    record Data(int reqId, byte[] bytes) implements Frame {
        @Override public byte type() { return 0x05; }
    }

    /** Server → client: end-of-stream marker for {@code reqId} (proto v1). */
    record DataEnd(int reqId) implements Frame {
        @Override public byte type() { return 0x06; }
    }

    /**
     * Server → client (proto v2 only): end-of-stream marker carrying the per-request
     * XXH3-128 hash. Lets the source compute the hash in a single pass over the bytes
     * (one disk read instead of two), which roughly doubles throughput on HDD-backed
     * sources where the first hash pass is uncached and seek-bound.
     *
     * <p>When {@code DataEndV2} is in use, the corresponding {@link DataHead#xxh3()}
     * field is filled with sixteen zero bytes by the source and ignored by the receiver.
     * Receivers verify against the hash carried here instead.
     */
    record DataEndV2(int reqId, byte[] xxh3) implements Frame {
        @Override public byte type() { return 0x09; }
    }

    /** Server → client: error reply for {@code reqId}; see error-code constants in {@link FrameCodec}. */
    record Err(int reqId, int code, String message) implements Frame {
        @Override public byte type() { return 0x07; }
    }

    /** Either side: graceful shutdown announcement. No payload. */
    record Bye() implements Frame {
        @Override public byte type() { return 0x08; }
    }
}
