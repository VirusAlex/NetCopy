package dev.netcopy.server;

import dev.netcopy.progress.ProgressBus;
import dev.netcopy.progress.ProgressEvent;
import io.javalin.Javalin;
import io.javalin.websocket.WsCloseContext;
import io.javalin.websocket.WsConfig;
import io.javalin.websocket.WsConnectContext;
import io.javalin.websocket.WsContext;
import io.javalin.websocket.WsMessageContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Wires the {@code /ws/progress} WebSocket endpoint into a {@link Javalin} server.
 *
 * <p>Wire protocol — see {@code tasks/contracts/data-formats.md}, sections "WebSocket — клиент
 * → сервер" and "WebSocket — сервер → клиент". Inbound text messages are parsed by
 * {@link ProgressEventJson#parseCommand(String)} into {@link ProgressEventJson.Subscribe},
 * {@link ProgressEventJson.Unsubscribe}, or {@link ProgressEventJson.UnsubscribeAll};
 * outbound events are rendered by {@link ProgressEventJson#toJson(ProgressEvent)}.
 *
 * <h2>Lifecycle</h2>
 * <ul>
 *   <li>{@code onConnect} — the session is registered with empty subscription state. No
 *       default subscription is created; the client must explicitly send {@code Subscribe}
 *       commands. Reconnects are therefore equivalent to a fresh connection: the client owns
 *       state and re-subscribes after re-opening the socket.</li>
 *   <li>{@code onMessage} — JSON parsed and dispatched. Malformed payloads or unknown
 *       commands are logged at WARN level and silently ignored (no error frame is sent back;
 *       the contract has no error frame).</li>
 *   <li>{@code onClose} — every active subscription for the session is closed and the
 *       session's per-context state is dropped.</li>
 * </ul>
 *
 * <h2>Throttling</h2>
 * Only {@link ProgressEvent.TransferProgress} events are throttled, on a per-{@code (session,
 * transferId)} basis: events arriving within {@value #THROTTLE_INTERVAL_MS} ms of the previous
 * forwarded event for the same key are dropped. Other event types are forwarded unconditionally.
 * This caps the per-transfer push rate at five updates per second per WebSocket session, which
 * matches the acceptance criterion in {@code tasks/wave2/T2.7-progress-ws.md}.
 *
 * <p>Throttling state lives in a {@link Map} keyed by {@code transferId} that is itself stored
 * per-{@link WsContext} via {@link WsContext#sessionAttribute}; this means the state is
 * automatically reclaimed when the session ends and Jetty drops its session reference.
 */
public final class ProgressWebSocket {

    private static final Logger log = LoggerFactory.getLogger(ProgressWebSocket.class);

    /** Path the endpoint is registered under. */
    public static final String PATH = "/ws/progress";

    /** Minimum gap between two consecutive {@code TransferProgress} events per (session, transferId). */
    static final long THROTTLE_INTERVAL_MS = 200L;

    /**
     * Per-session state. Javalin 6's {@link WsContext} only exposes a read-only
     * {@code sessionAttribute(String)} on the WebSocket side, so we keep mutable per-session state
     * here keyed by {@link WsContext#sessionId()}. Entries are removed in {@link #onClose}.
     */
    private record SessionState(
        ConcurrentHashMap<String, AutoCloseable> subs,
        ConcurrentHashMap<String, Long> lastSent
    ) {
        SessionState() {
            this(new ConcurrentHashMap<>(), new ConcurrentHashMap<>());
        }
    }

    private static final ConcurrentHashMap<String, SessionState> SESSIONS = new ConcurrentHashMap<>();

    private ProgressWebSocket() {}

    /**
     * Registers {@code /ws/progress} on {@code app}. The handler bridges incoming subscribe /
     * unsubscribe commands to {@code bus} and forwards every received {@link ProgressEvent} to
     * the WebSocket as JSON.
     *
     * @throws NullPointerException if any argument is {@code null}
     */
    public static void register(Javalin app, ProgressBus bus) {
        Objects.requireNonNull(app, "app");
        Objects.requireNonNull(bus, "bus");
        app.ws(PATH, ws -> configure(ws, bus));
    }

    private static void configure(WsConfig ws, ProgressBus bus) {
        ws.onConnect(ctx -> onConnect(ctx));
        ws.onMessage(ctx -> onMessage(ctx, bus));
        ws.onClose(ctx -> onClose(ctx));
        ws.onError(ctx -> {
            Throwable err = ctx.error();
            if (err == null) return;
            // Idle-timeout disconnects are routine: the browser tab keeps the
            // socket open, but if the user is just looking at the panel
            // without active transfers there is nothing to send for ages, and
            // Jetty trips its idle deadline. The UI reconnects with backoff,
            // so this is informational — not WARN-worthy.
            String msg = err.getClass().getSimpleName();
            if (msg.contains("Timeout") || msg.contains("Idle")) {
                log.debug("ws/progress idle timeout on session {} (client will reconnect)",
                          ctx.sessionId());
            } else {
                log.warn("ws/progress error on session {}: {}", ctx.sessionId(), err.toString());
            }
        });
    }

    // ---------------------------------------------------------------------------------------------
    // Lifecycle handlers
    // ---------------------------------------------------------------------------------------------

    private static void onConnect(WsConnectContext ctx) {
        SESSIONS.put(ctx.sessionId(), new SessionState());
        if (log.isDebugEnabled()) {
            log.debug("ws/progress connected: session={}", ctx.sessionId());
        }
    }

    private static void onMessage(WsMessageContext ctx, ProgressBus bus) {
        ProgressEventJson.ClientCommand cmd;
        try {
            cmd = ProgressEventJson.parseCommand(ctx.message());
        } catch (RuntimeException ex) {
            log.warn("ws/progress: rejecting malformed message on session {}: {}",
                     ctx.sessionId(), ex.getMessage());
            return;
        }

        switch (cmd) {
            case ProgressEventJson.Subscribe s -> doSubscribe(ctx, bus, s.transferId());
            case ProgressEventJson.Unsubscribe u -> doUnsubscribe(ctx, u.transferId());
            case ProgressEventJson.UnsubscribeAll ignored -> doUnsubscribeAll(ctx);
        }
    }

    private static void onClose(WsCloseContext ctx) {
        SessionState state = SESSIONS.remove(ctx.sessionId());
        if (state != null) {
            for (String tid : new HashMap<>(state.subs()).keySet()) {
                AutoCloseable closer = state.subs().remove(tid);
                closeQuietly(closer, ctx, tid);
            }
        }
        if (log.isDebugEnabled()) {
            log.debug("ws/progress closed: session={}", ctx.sessionId());
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Command dispatch
    // ---------------------------------------------------------------------------------------------

    /** Sentinel map key for the wildcard subscription (which has {@code transferId == null}).
     *  ConcurrentHashMap forbids null keys, so we map the wildcard to this constant. */
    private static final String WILDCARD_KEY = "*";

    /**
     * Hard per-session cap on the number of distinct transferIds (incl. the wildcard) that a
     * single WebSocket session may subscribe to. Prevents an authenticated client from creating
     * 2^31 left-over ProgressBus subscriptions and OOM-ing the server. The UI in practice ever
     * holds either one wildcard sub or a handful of transfer-specific subs, so 256 is well
     * above honest use.
     */
    private static final int MAX_SUBS_PER_SESSION = 256;

    private static void doSubscribe(WsContext ctx, ProgressBus bus, String transferId) {
        Map<String, AutoCloseable> subs = subsOf(ctx);
        if (subs == null) {
            // Session already closed.
            return;
        }
        String key = (transferId == null) ? WILDCARD_KEY : transferId;
        // Idempotent: a second Subscribe for the same transferId is a no-op.
        if (subs.containsKey(key)) {
            return;
        }
        if (subs.size() >= MAX_SUBS_PER_SESSION) {
            log.warn("ws: dropping Subscribe(transferId={}) on session {} — subscription cap {} reached",
                     transferId, ctx.sessionId(), MAX_SUBS_PER_SESSION);
            return;
        }
        AutoCloseable subscription = bus.subscribe(transferId, ev -> deliver(ctx, ev));
        AutoCloseable previous = subs.putIfAbsent(key, subscription);
        if (previous != null) {
            // Lost the race against another Subscribe — drop the duplicate subscription.
            closeQuietly(subscription, ctx, key);
        }
    }

    private static void doUnsubscribe(WsContext ctx, String transferId) {
        Map<String, AutoCloseable> subs = subsOf(ctx);
        if (subs == null) {
            return;
        }
        AutoCloseable closer = subs.remove(transferId);
        if (closer != null) {
            closeQuietly(closer, ctx, transferId);
        }
        Map<String, Long> lastSent = lastSentOf(ctx);
        if (lastSent != null) {
            lastSent.remove(transferId);
        }
    }

    private static void doUnsubscribeAll(WsContext ctx) {
        Map<String, AutoCloseable> subs = subsOf(ctx);
        if (subs == null) {
            return;
        }
        for (String tid : new HashMap<>(subs).keySet()) {
            AutoCloseable closer = subs.remove(tid);
            closeQuietly(closer, ctx, tid);
        }
        Map<String, Long> lastSent = lastSentOf(ctx);
        if (lastSent != null) {
            lastSent.clear();
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Outbound delivery + throttling
    // ---------------------------------------------------------------------------------------------

    private static void deliver(WsContext ctx, ProgressEvent ev) {
        if (ev instanceof ProgressEvent.TransferProgress) {
            if (!allowProgress(ctx, ev.transferId())) {
                return;
            }
        }
        try {
            ctx.send(ProgressEventJson.toJson(ev));
        } catch (RuntimeException ex) {
            // The session may have closed between subscribe and publish; nothing actionable.
            log.debug("ws/progress: send failed on session {} for {}: {}",
                      ctx.sessionId(), ev.getClass().getSimpleName(), ex.toString());
        }
    }

    /**
     * Returns {@code true} if a {@code TransferProgress} event for {@code transferId} should
     * be forwarded right now, and updates the per-(session, transferId) timestamp. Returns
     * {@code false} if the event must be dropped because the previous one was sent less than
     * {@link #THROTTLE_INTERVAL_MS} ago.
     */
    private static boolean allowProgress(WsContext ctx, String transferId) {
        Map<String, Long> lastSent = lastSentOf(ctx);
        if (lastSent == null) {
            // Session closed — drop.
            return false;
        }
        return shouldForwardProgress(lastSent, transferId, System.currentTimeMillis());
    }

    /**
     * Pure version of {@link #allowProgress(WsContext, String)} used in tests. Returns
     * {@code true} and updates {@code lastSent} if {@code nowMs} is at least
     * {@link #THROTTLE_INTERVAL_MS} after the previous timestamp for {@code transferId}; returns
     * {@code false} otherwise (and leaves {@code lastSent} untouched).
     */
    static boolean shouldForwardProgress(Map<String, Long> lastSent, String transferId, long nowMs) {
        Long previous = lastSent.get(transferId);
        if (previous != null && (nowMs - previous) < THROTTLE_INTERVAL_MS) {
            return false;
        }
        lastSent.put(transferId, nowMs);
        return true;
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private static Map<String, AutoCloseable> subsOf(WsContext ctx) {
        SessionState state = SESSIONS.get(ctx.sessionId());
        return state == null ? null : state.subs();
    }

    private static Map<String, Long> lastSentOf(WsContext ctx) {
        SessionState state = SESSIONS.get(ctx.sessionId());
        return state == null ? null : state.lastSent();
    }

    private static void closeQuietly(AutoCloseable closer, WsContext ctx, String transferId) {
        if (closer == null) {
            return;
        }
        try {
            closer.close();
        } catch (Exception ex) {
            log.warn("ws/progress: closing subscription for session={} transferId={} failed: {}",
                     ctx.sessionId(), transferId, ex.toString());
        }
    }
}
