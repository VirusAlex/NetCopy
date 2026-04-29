package dev.netcopy.server;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link ProgressWebSocket}. The full WebSocket round-trip is covered by an
 * integration test elsewhere (Javalin must be started against a real port); this class only
 * exercises the throttling logic, which is the only piece of {@code ProgressWebSocket} with
 * non-trivial behaviour that can be tested without a live socket.
 */
class ProgressWebSocketTest {

    @Test
    void firstProgressEventIsForwarded() {
        Map<String, Long> lastSent = new HashMap<>();
        assertTrue(ProgressWebSocket.shouldForwardProgress(lastSent, "t-1", 1_000L));
        assertEquals(1_000L, lastSent.get("t-1"));
    }

    @Test
    void secondProgressEventWithinIntervalIsDropped() {
        Map<String, Long> lastSent = new HashMap<>();
        ProgressWebSocket.shouldForwardProgress(lastSent, "t-1", 1_000L);

        // 199ms later: still under the 200ms throttle window.
        assertFalse(ProgressWebSocket.shouldForwardProgress(lastSent, "t-1", 1_199L));
        // Timestamp must NOT be updated when the event is dropped — otherwise a steady
        // stream of high-frequency events would push the next allowed event arbitrarily far
        // into the future.
        assertEquals(1_000L, lastSent.get("t-1"));
    }

    @Test
    void progressEventAtExactlyTheIntervalIsForwarded() {
        Map<String, Long> lastSent = new HashMap<>();
        ProgressWebSocket.shouldForwardProgress(lastSent, "t-1", 1_000L);

        // 200ms is the boundary — strictly less than the interval is dropped, equal is allowed.
        assertTrue(ProgressWebSocket.shouldForwardProgress(lastSent, "t-1", 1_200L));
        assertEquals(1_200L, lastSent.get("t-1"));
    }

    @Test
    void progressEventAfterIntervalIsForwarded() {
        Map<String, Long> lastSent = new HashMap<>();
        ProgressWebSocket.shouldForwardProgress(lastSent, "t-1", 1_000L);

        assertTrue(ProgressWebSocket.shouldForwardProgress(lastSent, "t-1", 5_000L));
        assertEquals(5_000L, lastSent.get("t-1"));
    }

    @Test
    void throttleIsPerTransferId() {
        Map<String, Long> lastSent = new HashMap<>();
        // Both transfers send their first event at the same instant — both must go through.
        assertTrue(ProgressWebSocket.shouldForwardProgress(lastSent, "t-1", 1_000L));
        assertTrue(ProgressWebSocket.shouldForwardProgress(lastSent, "t-2", 1_000L));

        // 50ms later: each transfer's second event is independently throttled.
        assertFalse(ProgressWebSocket.shouldForwardProgress(lastSent, "t-1", 1_050L));
        assertFalse(ProgressWebSocket.shouldForwardProgress(lastSent, "t-2", 1_050L));
    }

    @Test
    void burstOfTenEventsInOneSecondYieldsExactlyFiveForwarded() {
        // Acceptance criterion: ≤5 TransferProgress events per second per transferId.
        Map<String, Long> lastSent = new HashMap<>();
        long base = 10_000L;
        int forwarded = 0;
        // 10 events at 100ms intervals across one second.
        for (int i = 0; i < 10; i++) {
            if (ProgressWebSocket.shouldForwardProgress(lastSent, "t-1", base + i * 100L)) {
                forwarded++;
            }
        }
        // With a 200ms throttle and 100ms spacing, every other event is forwarded → 5.
        assertEquals(5, forwarded);
    }

    @Test
    void throttleIntervalIsTwoHundredMillis() {
        // Wave-2 spec pins the throttle window at 200ms; guard against accidental edits.
        assertEquals(200L, ProgressWebSocket.THROTTLE_INTERVAL_MS);
    }
}
