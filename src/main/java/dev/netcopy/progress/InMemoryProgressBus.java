package dev.netcopy.progress;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * Default in-memory {@link ProgressBus} implementation.
 *
 * <p>Subscribers are kept in {@link CopyOnWriteArrayList}s keyed by {@code transferId} (a special
 * {@link #WILDCARD} key holds wildcard subscribers). The COW lists guarantee that snapshots
 * iterated during {@link #publish} are unaffected by concurrent subscribe / unsubscribe, which is
 * exactly the behaviour we want for synchronous fan-out.
 *
 * <p>{@link #publish} delivers to per-transfer subscribers first and then to wildcard ones. A
 * subscriber that throws is logged at WARN level and does not break the fan-out.
 */
public final class InMemoryProgressBus implements ProgressBus {

    private static final Logger log = LoggerFactory.getLogger(InMemoryProgressBus.class);

    /** Sentinel key under which wildcard subscribers are stored. */
    static final String WILDCARD = "*";

    private final ConcurrentHashMap<String, CopyOnWriteArrayList<Consumer<ProgressEvent>>> subscribers =
        new ConcurrentHashMap<>();

    @Override
    public void publish(ProgressEvent ev) {
        Objects.requireNonNull(ev, "ev");
        Objects.requireNonNull(ev.transferId(), "ev.transferId()");

        deliver(subscribers.get(ev.transferId()), ev);
        deliver(subscribers.get(WILDCARD), ev);
    }

    @Override
    public AutoCloseable subscribe(String transferId, Consumer<ProgressEvent> handler) {
        Objects.requireNonNull(handler, "handler");
        String key = (transferId == null) ? WILDCARD : transferId;

        CopyOnWriteArrayList<Consumer<ProgressEvent>> list =
            subscribers.computeIfAbsent(key, k -> new CopyOnWriteArrayList<>());
        list.add(handler);

        return new Subscription(key, handler);
    }

    private void deliver(List<Consumer<ProgressEvent>> list, ProgressEvent ev) {
        if (list == null || list.isEmpty()) {
            return;
        }
        for (Consumer<ProgressEvent> handler : list) {
            try {
                handler.accept(ev);
            } catch (RuntimeException ex) {
                log.warn("Progress subscriber threw while handling {} for transferId={}",
                         ev.getClass().getSimpleName(), ev.transferId(), ex);
            }
        }
    }

    /** Removes {@code handler} from the list for {@code key}. Idempotent. */
    private void unsubscribe(String key, Consumer<ProgressEvent> handler) {
        CopyOnWriteArrayList<Consumer<ProgressEvent>> list = subscribers.get(key);
        if (list == null) {
            return;
        }
        list.remove(handler);
        // Best-effort cleanup of empty buckets. Safe with COW: if a concurrent subscribe re-adds
        // before we remove, the remove() returns false and the bucket survives.
        if (list.isEmpty()) {
            subscribers.remove(key, list);
        }
    }

    private final class Subscription implements AutoCloseable {
        private final String key;
        private final Consumer<ProgressEvent> handler;
        private volatile boolean closed;

        Subscription(String key, Consumer<ProgressEvent> handler) {
            this.key = key;
            this.handler = handler;
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            unsubscribe(key, handler);
        }
    }
}
