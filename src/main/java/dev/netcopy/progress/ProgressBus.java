package dev.netcopy.progress;

import java.util.function.Consumer;

/**
 * In-process publish/subscribe bus for {@link ProgressEvent}s.
 *
 * <p>Producers (transfer scheduler, blob pullers, finalizer) call {@link #publish} to fan-out
 * events to interested consumers. Consumers are typically WebSocket handlers, log writers or
 * tests. Subscriptions are scoped to a single {@code transferId} or all transfers (wildcard,
 * {@code transferId == null}).
 *
 * <p>Implementations <em>must</em> be safe for concurrent {@link #publish} and {@link #subscribe}
 * calls. Delivery is synchronous on the publisher's thread; if a consumer needs to off-load work
 * (e.g. push to an outbound websocket queue) it is the consumer's responsibility to do so.
 */
public interface ProgressBus {

    /**
     * Synchronously delivers {@code ev} to every subscriber of {@code ev.transferId()} as well as
     * every wildcard subscriber. Exceptions thrown by a subscriber must not prevent delivery to
     * the remaining subscribers.
     */
    void publish(ProgressEvent ev);

    /**
     * Registers {@code handler} for events of the given {@code transferId}. Pass {@code null} to
     * receive events for all transfers (wildcard subscription).
     *
     * <p>The returned {@link AutoCloseable} removes the handler from this bus when closed.
     * Closing it more than once is a no-op.
     */
    AutoCloseable subscribe(String transferId, Consumer<ProgressEvent> handler);
}
