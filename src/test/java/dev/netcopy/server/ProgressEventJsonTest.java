package dev.netcopy.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.netcopy.progress.ProgressEvent;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProgressEventJsonTest {

    private static final ObjectMapper M = new ObjectMapper();

    // -----------------------------------------------------------------------------------------
    // ProgressEvent → JSON
    // -----------------------------------------------------------------------------------------

    @Test
    void serializesManifestReady() throws Exception {
        ProgressEvent.ManifestReady ev = new ProgressEvent.ManifestReady(
            "t-1", 1714000001234L, "m-uuid", 5_500_000_000L, 3);

        JsonNode n = M.readTree(ProgressEventJson.toJson(ev));
        assertEquals("ManifestReady", n.get("type").asText());
        assertEquals("t-1", n.get("transferId").asText());
        assertEquals(1714000001234L, n.get("timestamp").asLong());
        assertEquals("m-uuid", n.get("manifestId").asText());
        assertEquals(5_500_000_000L, n.get("totalBytes").asLong());
        assertEquals(3, n.get("totalFiles").asInt());
    }

    @Test
    void serializesTransferStarted() throws Exception {
        ProgressEvent.TransferStarted ev = new ProgressEvent.TransferStarted("t-1", 42L, "tcp");

        JsonNode n = M.readTree(ProgressEventJson.toJson(ev));
        assertEquals("TransferStarted", n.get("type").asText());
        assertEquals("t-1", n.get("transferId").asText());
        assertEquals(42L, n.get("timestamp").asLong());
        assertEquals("tcp", n.get("protocol").asText());
    }

    @Test
    void serializesTransferProgressWithFiles() throws Exception {
        ProgressEvent.TransferProgress ev = new ProgressEvent.TransferProgress(
            "t-1", 100L,
            1234567L, 5_500_000_000L,
            1, 3,
            102_400_000L, 95_000_000L,
            List.of(
                new ProgressEvent.FileSnapshot("f7", "movies/big.mkv", 1234L, 5_368_709_120L, "downloading", 0L),
                new ProgressEvent.FileSnapshot("f8", "docs/x.txt", 50L, 100L, "verifying", 0L)
            ));

        JsonNode n = M.readTree(ProgressEventJson.toJson(ev));
        assertEquals("TransferProgress", n.get("type").asText());
        assertEquals("t-1", n.get("transferId").asText());
        assertEquals(100L, n.get("timestamp").asLong());
        assertEquals(1234567L, n.get("bytesDone").asLong());
        assertEquals(5_500_000_000L, n.get("totalBytes").asLong());
        assertEquals(1, n.get("filesDone").asInt());
        assertEquals(3, n.get("totalFiles").asInt());
        assertEquals(102_400_000L, n.get("currentThroughputBps").asLong());
        assertEquals(95_000_000L, n.get("avgThroughputBps").asLong());

        JsonNode files = n.get("currentFiles");
        assertTrue(files.isArray());
        assertEquals(2, files.size());

        JsonNode f0 = files.get(0);
        assertEquals("f7", f0.get("fileId").asText());
        assertEquals("movies/big.mkv", f0.get("relPath").asText());
        assertEquals(1234L, f0.get("bytesDone").asLong());
        assertEquals(5_368_709_120L, f0.get("size").asLong());
        assertEquals("downloading", f0.get("state").asText());
        assertEquals("verifying", files.get(1).get("state").asText());
    }

    @Test
    void serializesTransferProgressWithEmptyFiles() throws Exception {
        ProgressEvent.TransferProgress ev = new ProgressEvent.TransferProgress(
            "t-1", 100L, 0L, 0L, 0, 0, 0L, 0L, List.of());

        JsonNode n = M.readTree(ProgressEventJson.toJson(ev));
        JsonNode files = n.get("currentFiles");
        assertTrue(files.isArray());
        assertEquals(0, files.size());
    }

    @Test
    void serializesChunkCompleted() throws Exception {
        ProgressEvent.ChunkCompleted ev = new ProgressEvent.ChunkCompleted(
            "t-1", 200L, "f7", 5, 33_554_432L);

        JsonNode n = M.readTree(ProgressEventJson.toJson(ev));
        assertEquals("ChunkCompleted", n.get("type").asText());
        assertEquals("t-1", n.get("transferId").asText());
        assertEquals(200L, n.get("timestamp").asLong());
        assertEquals("f7", n.get("fileId").asText());
        assertEquals(5, n.get("chunkIdx").asInt());
        assertEquals(33_554_432L, n.get("bytes").asLong());
    }

    @Test
    void serializesFileCompleted() throws Exception {
        ProgressEvent.FileCompleted ev = new ProgressEvent.FileCompleted(
            "t-1", 300L, "f7", "movies/big.mkv", 5_368_709_120L, "deadbeefcafef00d");

        JsonNode n = M.readTree(ProgressEventJson.toJson(ev));
        assertEquals("FileCompleted", n.get("type").asText());
        assertEquals("t-1", n.get("transferId").asText());
        assertEquals(300L, n.get("timestamp").asLong());
        assertEquals("f7", n.get("fileId").asText());
        assertEquals("movies/big.mkv", n.get("relPath").asText());
        assertEquals(5_368_709_120L, n.get("size").asLong());
        assertEquals("deadbeefcafef00d", n.get("hashHex").asText());
    }

    @Test
    void serializesFileSkipped() throws Exception {
        ProgressEvent.FileSkipped ev = new ProgressEvent.FileSkipped(
            "t-1", 400L, "f7", "movies/big.mkv", "target_exists");

        JsonNode n = M.readTree(ProgressEventJson.toJson(ev));
        assertEquals("FileSkipped", n.get("type").asText());
        assertEquals("f7", n.get("fileId").asText());
        assertEquals("movies/big.mkv", n.get("relPath").asText());
        assertEquals("target_exists", n.get("reason").asText());
    }

    @Test
    void serializesTransferPaused() throws Exception {
        ProgressEvent.TransferPaused ev = new ProgressEvent.TransferPaused("t-1", 500L, "user");

        JsonNode n = M.readTree(ProgressEventJson.toJson(ev));
        assertEquals("TransferPaused", n.get("type").asText());
        assertEquals("user", n.get("reason").asText());
    }

    @Test
    void serializesTransferCompleted() throws Exception {
        ProgressEvent.TransferCompleted ev = new ProgressEvent.TransferCompleted(
            "t-1", 600L, 60_000L, 95_000_000L, "tcp");

        JsonNode n = M.readTree(ProgressEventJson.toJson(ev));
        assertEquals("TransferCompleted", n.get("type").asText());
        assertEquals(60_000L, n.get("totalDurationMs").asLong());
        assertEquals(95_000_000L, n.get("avgThroughputBps").asLong());
        assertEquals("tcp", n.get("protocol").asText());
    }

    @Test
    void serializesTransferFailed() throws Exception {
        ProgressEvent.TransferFailed ev = new ProgressEvent.TransferFailed(
            "t-1", 700L, "source_changed", "movies/big.mkv mtime mismatch");

        JsonNode n = M.readTree(ProgressEventJson.toJson(ev));
        assertEquals("TransferFailed", n.get("type").asText());
        assertEquals("source_changed", n.get("reason").asText());
        assertEquals("movies/big.mkv mtime mismatch", n.get("detail").asText());
    }

    @Test
    void everyEventCarriesTypeAndTransferIdAndTimestamp() throws Exception {
        long ts = 1234567890L;
        List<ProgressEvent> all = List.of(
            new ProgressEvent.ManifestReady("t", ts, "m", 1L, 1),
            new ProgressEvent.TransferStarted("t", ts, "tcp"),
            new ProgressEvent.TransferProgress("t", ts, 1L, 2L, 0, 1, 0L, 0L, List.of()),
            new ProgressEvent.ChunkCompleted("t", ts, "f", 0, 1L),
            new ProgressEvent.FileCompleted("t", ts, "f", "p", 1L, "h"),
            new ProgressEvent.FileSkipped("t", ts, "f", "p", "r"),
            new ProgressEvent.TransferPaused("t", ts, "r"),
            new ProgressEvent.TransferCompleted("t", ts, 1L, 1L, "tcp"),
            new ProgressEvent.TransferFailed("t", ts, "r", "d")
        );

        for (ProgressEvent ev : all) {
            JsonNode n = M.readTree(ProgressEventJson.toJson(ev));
            assertTrue(n.has("type"), "missing type for " + ev.getClass().getSimpleName());
            assertEquals("t", n.get("transferId").asText());
            assertEquals(ts, n.get("timestamp").asLong());
        }
    }

    @Test
    void rejectsNullEvent() {
        assertThrows(NullPointerException.class, () -> ProgressEventJson.toJson(null));
    }

    // -----------------------------------------------------------------------------------------
    // Client → server commands
    // -----------------------------------------------------------------------------------------

    @Test
    void parsesSubscribe() {
        ProgressEventJson.ClientCommand cmd =
            ProgressEventJson.parseCommand("{\"type\":\"Subscribe\",\"transferId\":\"t-1\"}");
        ProgressEventJson.Subscribe s = assertInstanceOf(ProgressEventJson.Subscribe.class, cmd);
        assertEquals("t-1", s.transferId());
    }

    @Test
    void parsesUnsubscribe() {
        ProgressEventJson.ClientCommand cmd =
            ProgressEventJson.parseCommand("{\"type\":\"Unsubscribe\",\"transferId\":\"t-1\"}");
        ProgressEventJson.Unsubscribe u = assertInstanceOf(ProgressEventJson.Unsubscribe.class, cmd);
        assertEquals("t-1", u.transferId());
    }

    @Test
    void parsesUnsubscribeAll() {
        ProgressEventJson.ClientCommand cmd =
            ProgressEventJson.parseCommand("{\"type\":\"UnsubscribeAll\"}");
        assertInstanceOf(ProgressEventJson.UnsubscribeAll.class, cmd);
    }

    @Test
    void parseRejectsMalformedJson() {
        assertThrows(IllegalArgumentException.class,
            () -> ProgressEventJson.parseCommand("not json {{{"));
    }

    @Test
    void parseRejectsNonObjectJson() {
        assertThrows(IllegalArgumentException.class,
            () -> ProgressEventJson.parseCommand("[1, 2, 3]"));
        assertThrows(IllegalArgumentException.class,
            () -> ProgressEventJson.parseCommand("\"just-a-string\""));
        assertThrows(IllegalArgumentException.class,
            () -> ProgressEventJson.parseCommand("42"));
    }

    @Test
    void parseRejectsMissingType() {
        assertThrows(IllegalArgumentException.class,
            () -> ProgressEventJson.parseCommand("{\"transferId\":\"t-1\"}"));
    }

    @Test
    void parseRejectsUnknownType() {
        assertThrows(IllegalArgumentException.class,
            () -> ProgressEventJson.parseCommand("{\"type\":\"Pause\",\"transferId\":\"t-1\"}"));
    }

    @Test
    void parseSubscribeWithoutTransferIdReturnsWildcard() {
        // v0.2.0 broadened the wire protocol: a Subscribe with no transferId (or with the
        // literal "*") means "every transfer" — drives the UI's all-WS architecture without
        // per-id Subscribe chatter. Both omission and "*" decode to a Subscribe(null).
        ProgressEventJson.ClientCommand wildcardOmitted =
            ProgressEventJson.parseCommand("{\"type\":\"Subscribe\"}");
        ProgressEventJson.ClientCommand wildcardStar =
            ProgressEventJson.parseCommand("{\"type\":\"Subscribe\",\"transferId\":\"*\"}");
        assertNull(((ProgressEventJson.Subscribe) wildcardOmitted).transferId());
        assertNull(((ProgressEventJson.Subscribe) wildcardStar).transferId());
    }

    @Test
    void parseRejectsUnsubscribeWithEmptyTransferId() {
        assertThrows(IllegalArgumentException.class,
            () -> ProgressEventJson.parseCommand("{\"type\":\"Unsubscribe\",\"transferId\":\"\"}"));
    }

    @Test
    void parseRejectsNonStringType() {
        assertThrows(IllegalArgumentException.class,
            () -> ProgressEventJson.parseCommand("{\"type\":42}"));
    }

    @Test
    void parseRejectsNull() {
        assertThrows(NullPointerException.class, () -> ProgressEventJson.parseCommand(null));
    }
}
