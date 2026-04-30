package dev.netcopy.server;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.netcopy.progress.ProgressEvent;

import java.util.Objects;

/**
 * JSON codec for the WebSocket progress channel.
 *
 * <p>This class is the bridge between the typed in-process {@link ProgressEvent} sealed
 * hierarchy and the wire format defined in {@code tasks/contracts/data-formats.md}
 * (sections "WebSocket — клиент → сервер" and "WebSocket — сервер → клиент").
 *
 * <p>The discriminator field is {@code "type"} with values matching the record class names
 * verbatim ({@code "TransferProgress"}, {@code "ChunkCompleted"}, etc.). Field names follow
 * the contract document exactly.
 *
 * <p>Serialization is done by hand against {@link ObjectNode} rather than via Jackson
 * polymorphic annotations on {@code ProgressEvent} so that the {@code dev.netcopy.progress}
 * package stays free of any Jackson dependency.
 *
 * <p>This class is stateless and safe for concurrent use; the underlying
 * {@link ObjectMapper} instance is itself documented as thread-safe after configuration.
 */
public final class ProgressEventJson {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ProgressEventJson() {}

    // ---------------------------------------------------------------------------------------------
    // Server → client : ProgressEvent serialization
    // ---------------------------------------------------------------------------------------------

    /**
     * Serializes {@code ev} to its canonical wire JSON. Never returns {@code null}.
     *
     * @throws NullPointerException if {@code ev} is {@code null}
     * @throws IllegalStateException if Jackson fails to render the resulting tree (should be
     *         impossible given that we build the tree ourselves)
     */
    public static String toJson(ProgressEvent ev) {
        Objects.requireNonNull(ev, "ev");
        ObjectNode root = MAPPER.createObjectNode();

        switch (ev) {
            case ProgressEvent.ManifestReady m -> {
                writeHeader(root, "ManifestReady", m.transferId(), m.timestamp());
                root.put("manifestId", m.manifestId());
                root.put("totalBytes", m.totalBytes());
                root.put("totalFiles", m.totalFiles());
            }
            case ProgressEvent.TransferStarted s -> {
                writeHeader(root, "TransferStarted", s.transferId(), s.timestamp());
                root.put("protocol", s.protocol());
            }
            case ProgressEvent.TransferProgress p -> {
                writeHeader(root, "TransferProgress", p.transferId(), p.timestamp());
                root.put("bytesDone", p.bytesDone());
                root.put("totalBytes", p.totalBytes());
                root.put("filesDone", p.filesDone());
                root.put("totalFiles", p.totalFiles());
                root.put("currentThroughputBps", p.currentThroughputBps());
                root.put("avgThroughputBps", p.avgThroughputBps());
                ArrayNode files = root.putArray("currentFiles");
                if (p.currentFiles() != null) {
                    for (ProgressEvent.FileSnapshot fs : p.currentFiles()) {
                        ObjectNode fn = files.addObject();
                        fn.put("fileId", fs.fileId());
                        fn.put("relPath", fs.relPath());
                        fn.put("bytesDone", fs.bytesDone());
                        fn.put("size", fs.size());
                        fn.put("state", fs.state());
                        fn.put("verifyBytesDone", fs.verifyBytesDone());
                    }
                }
            }
            case ProgressEvent.ChunkCompleted c -> {
                writeHeader(root, "ChunkCompleted", c.transferId(), c.timestamp());
                root.put("fileId", c.fileId());
                root.put("chunkIdx", c.chunkIdx());
                root.put("bytes", c.bytes());
            }
            case ProgressEvent.FileCompleted f -> {
                writeHeader(root, "FileCompleted", f.transferId(), f.timestamp());
                root.put("fileId", f.fileId());
                root.put("relPath", f.relPath());
                root.put("size", f.size());
                root.put("hashHex", f.hashHex());
            }
            case ProgressEvent.FileSkipped f -> {
                writeHeader(root, "FileSkipped", f.transferId(), f.timestamp());
                root.put("fileId", f.fileId());
                root.put("relPath", f.relPath());
                root.put("reason", f.reason());
            }
            case ProgressEvent.TransferPaused p -> {
                writeHeader(root, "TransferPaused", p.transferId(), p.timestamp());
                root.put("reason", p.reason());
            }
            case ProgressEvent.TransferCompleted c -> {
                writeHeader(root, "TransferCompleted", c.transferId(), c.timestamp());
                root.put("totalDurationMs", c.totalDurationMs());
                root.put("avgThroughputBps", c.avgThroughputBps());
                root.put("protocol", c.protocol());
            }
            case ProgressEvent.TransferFailed f -> {
                writeHeader(root, "TransferFailed", f.transferId(), f.timestamp());
                root.put("reason", f.reason());
                root.put("detail", f.detail());
            }
            case ProgressEvent.TransferRegistered r -> {
                writeHeader(root, "TransferRegistered", r.transferId(), r.timestamp());
                root.put("state", r.state());
                root.put("protocol", r.protocol());
                root.put("peerUrl", r.peerUrl());
                root.put("totalBytes", r.totalBytes());
                root.put("totalFiles", r.totalFiles());
            }
            case ProgressEvent.TransferDismissed d -> {
                writeHeader(root, "TransferDismissed", d.transferId(), d.timestamp());
            }
        }

        try {
            return MAPPER.writeValueAsString(root);
        } catch (JsonProcessingException ex) {
            // We constructed the tree ourselves, so this is genuinely unexpected.
            throw new IllegalStateException("failed to render ProgressEvent JSON", ex);
        }
    }

    private static void writeHeader(ObjectNode root, String type, String transferId, long timestamp) {
        root.put("type", type);
        root.put("transferId", transferId);
        root.put("timestamp", timestamp);
    }

    // ---------------------------------------------------------------------------------------------
    // Client → server : Subscribe / Unsubscribe / UnsubscribeAll
    // ---------------------------------------------------------------------------------------------

    /** Marker for the three commands a WebSocket client may send. */
    public sealed interface ClientCommand permits Subscribe, Unsubscribe, UnsubscribeAll {}

    /**
     * {@code {"type":"Subscribe","transferId":"..."}} or {@code {"type":"Subscribe"}} for a
     * wildcard subscription that receives every event for every transfer. The wildcard form
     * is what the UI uses to avoid polling: connect once, get every transfer's lifecycle
     * (including newly-registered ones via {@code TransferRegistered}).
     *
     * <p>{@link #transferId()} is {@code null} for wildcard subscriptions.
     */
    public record Subscribe(String transferId) implements ClientCommand {
        // No requireNonNull — null means wildcard.
    }

    /** {@code {"type":"Unsubscribe","transferId":"..."}} */
    public record Unsubscribe(String transferId) implements ClientCommand {
        public Unsubscribe {
            Objects.requireNonNull(transferId, "transferId");
        }
    }

    /** {@code {"type":"UnsubscribeAll"}} */
    public record UnsubscribeAll() implements ClientCommand {}

    /**
     * Parses an incoming client message into one of the three {@link ClientCommand} variants.
     *
     * @throws IllegalArgumentException if {@code json} is not valid JSON, has no {@code "type"}
     *         field, or specifies an unknown command type / is missing required fields
     * @throws NullPointerException if {@code json} is {@code null}
     */
    public static ClientCommand parseCommand(String json) {
        Objects.requireNonNull(json, "json");
        JsonNode root;
        try {
            root = MAPPER.readTree(json);
        } catch (JsonProcessingException ex) {
            throw new IllegalArgumentException("malformed JSON: " + ex.getMessage(), ex);
        }
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("expected a JSON object, got: " + json);
        }
        JsonNode typeNode = root.get("type");
        if (typeNode == null || !typeNode.isTextual()) {
            throw new IllegalArgumentException("missing or non-string \"type\" field");
        }
        String type = typeNode.asText();
        return switch (type) {
            case "Subscribe" -> new Subscribe(parseSubscribeTransferId(root));
            case "Unsubscribe" -> new Unsubscribe(requireString(root, "transferId"));
            case "UnsubscribeAll" -> new UnsubscribeAll();
            default -> throw new IllegalArgumentException("unknown command type: " + type);
        };
    }

    /**
     * Subscribe accepts either a real {@code transferId} (subscribe to one transfer) or no
     * {@code transferId} field at all / the literal {@code "*"} (wildcard — subscribe to
     * every transfer). Returns {@code null} for the wildcard form.
     */
    private static String parseSubscribeTransferId(JsonNode root) {
        JsonNode n = root.get("transferId");
        if (n == null || n.isNull()) {
            return null;
        }
        if (!n.isTextual()) {
            throw new IllegalArgumentException("\"transferId\" must be a string when present");
        }
        String s = n.asText();
        if (s.isEmpty() || "*".equals(s)) {
            return null;
        }
        return s;
    }

    private static String requireString(JsonNode root, String field) {
        JsonNode n = root.get(field);
        if (n == null || !n.isTextual() || n.asText().isEmpty()) {
            throw new IllegalArgumentException("missing or empty string field \"" + field + "\"");
        }
        return n.asText();
    }
}
