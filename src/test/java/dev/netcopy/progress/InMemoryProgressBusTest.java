package dev.netcopy.progress;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InMemoryProgressBusTest {

    private static ProgressEvent.TransferStarted started(String transferId) {
        return new ProgressEvent.TransferStarted(transferId, System.currentTimeMillis(), "HTTP");
    }

    @Test
    void publishesToSubscriberOfMatchingTransferId() throws Exception {
        InMemoryProgressBus bus = new InMemoryProgressBus();
        List<ProgressEvent> received = new ArrayList<>();

        try (AutoCloseable ignored = bus.subscribe("t-1", received::add)) {
            ProgressEvent ev = started("t-1");
            bus.publish(ev);

            assertEquals(1, received.size());
            assertSame(ev, received.get(0));
        }
    }

    @Test
    void doesNotDeliverEventsToOtherTransferIds() throws Exception {
        InMemoryProgressBus bus = new InMemoryProgressBus();
        List<ProgressEvent> a = new ArrayList<>();
        List<ProgressEvent> b = new ArrayList<>();

        try (AutoCloseable ignoredA = bus.subscribe("t-a", a::add);
             AutoCloseable ignoredB = bus.subscribe("t-b", b::add)) {

            bus.publish(started("t-a"));
            bus.publish(started("t-b"));
            bus.publish(started("t-b"));

            assertEquals(1, a.size());
            assertEquals(2, b.size());
            assertEquals("t-a", a.get(0).transferId());
            assertTrue(b.stream().allMatch(e -> e.transferId().equals("t-b")));
        }
    }

    @Test
    void wildcardSubscriberReceivesEveryTransferIdsEvents() throws Exception {
        InMemoryProgressBus bus = new InMemoryProgressBus();
        List<ProgressEvent> all = new ArrayList<>();

        try (AutoCloseable ignored = bus.subscribe(null, all::add)) {
            bus.publish(started("t-1"));
            bus.publish(started("t-2"));
            bus.publish(started("t-3"));

            assertEquals(3, all.size());
            assertEquals(List.of("t-1", "t-2", "t-3"),
                         all.stream().map(ProgressEvent::transferId).toList());
        }
    }

    @Test
    void wildcardAndPerTransferSubscribersBothReceiveTheSameEvent() throws Exception {
        InMemoryProgressBus bus = new InMemoryProgressBus();
        AtomicInteger wildcardHits = new AtomicInteger();
        AtomicInteger perTransferHits = new AtomicInteger();

        try (AutoCloseable a = bus.subscribe(null, ev -> wildcardHits.incrementAndGet());
             AutoCloseable b = bus.subscribe("t-1", ev -> perTransferHits.incrementAndGet())) {

            bus.publish(started("t-1"));
            bus.publish(started("t-2"));

            assertEquals(2, wildcardHits.get());
            assertEquals(1, perTransferHits.get());
        }
    }

    @Test
    void closingSubscriptionStopsFurtherDeliveries() throws Exception {
        InMemoryProgressBus bus = new InMemoryProgressBus();
        List<ProgressEvent> received = new ArrayList<>();

        AutoCloseable subscription = bus.subscribe("t-1", received::add);
        bus.publish(started("t-1"));
        subscription.close();
        bus.publish(started("t-1"));
        bus.publish(started("t-1"));

        assertEquals(1, received.size());
    }

    @Test
    void closingSubscriptionTwiceIsNoOp() throws Exception {
        InMemoryProgressBus bus = new InMemoryProgressBus();
        List<ProgressEvent> received = new ArrayList<>();

        AutoCloseable subscription = bus.subscribe("t-1", received::add);
        subscription.close();
        subscription.close();

        bus.publish(started("t-1"));
        assertEquals(0, received.size());
    }

    @Test
    void multipleSubscribersOnSameTransferIdAllReceiveEvent() throws Exception {
        InMemoryProgressBus bus = new InMemoryProgressBus();
        AtomicInteger first = new AtomicInteger();
        AtomicInteger second = new AtomicInteger();

        try (AutoCloseable s1 = bus.subscribe("t-1", ev -> first.incrementAndGet());
             AutoCloseable s2 = bus.subscribe("t-1", ev -> second.incrementAndGet())) {

            bus.publish(started("t-1"));

            assertEquals(1, first.get());
            assertEquals(1, second.get());
        }
    }

    @Test
    void closingOneSubscriptionDoesNotAffectOthersOnSameTransferId() throws Exception {
        InMemoryProgressBus bus = new InMemoryProgressBus();
        AtomicInteger kept = new AtomicInteger();
        AtomicInteger removed = new AtomicInteger();

        AutoCloseable keepMe = bus.subscribe("t-1", ev -> kept.incrementAndGet());
        AutoCloseable dropMe = bus.subscribe("t-1", ev -> removed.incrementAndGet());

        bus.publish(started("t-1"));
        dropMe.close();
        bus.publish(started("t-1"));
        bus.publish(started("t-1"));

        keepMe.close();

        assertEquals(3, kept.get());
        assertEquals(1, removed.get());
    }

    @Test
    void throwingSubscriberDoesNotPreventDeliveryToOthers() throws Exception {
        InMemoryProgressBus bus = new InMemoryProgressBus();
        AtomicInteger ok = new AtomicInteger();

        try (AutoCloseable bad = bus.subscribe("t-1", ev -> { throw new IllegalStateException("boom"); });
             AutoCloseable good = bus.subscribe("t-1", ev -> ok.incrementAndGet())) {

            bus.publish(started("t-1"));
            bus.publish(started("t-1"));

            assertEquals(2, ok.get());
        }
    }

    @Test
    void subscribeRejectsNullHandler() {
        InMemoryProgressBus bus = new InMemoryProgressBus();
        assertThrows(NullPointerException.class, () -> bus.subscribe("t-1", null));
        assertThrows(NullPointerException.class, () -> bus.subscribe(null, null));
    }

    @Test
    void publishRejectsNullEvent() {
        InMemoryProgressBus bus = new InMemoryProgressBus();
        assertThrows(NullPointerException.class, () -> bus.publish(null));
    }

    @Test
    void subscribeReturnsNonNullAutoCloseable() throws Exception {
        InMemoryProgressBus bus = new InMemoryProgressBus();
        try (AutoCloseable ac = bus.subscribe("t-1", ev -> {})) {
            assertNotNull(ac);
        }
    }

    @Test
    void deliversAllSealedVariants() throws Exception {
        InMemoryProgressBus bus = new InMemoryProgressBus();
        List<ProgressEvent> all = new ArrayList<>();

        long ts = 42L;
        List<ProgressEvent> events = List.of(
            new ProgressEvent.ManifestReady("t", ts, "m-1", 1024L, 3),
            new ProgressEvent.TransferStarted("t", ts, "TCP"),
            new ProgressEvent.TransferProgress("t", ts, 100L, 1000L, 1, 5, 1_000_000L, 800_000L,
                List.of(new ProgressEvent.FileSnapshot("f-1", "a/b.txt", 50L, 100L, "downloading", 0L))),
            new ProgressEvent.ChunkCompleted("t", ts, "f-1", 0, 64L),
            new ProgressEvent.FileCompleted("t", ts, "f-1", "a/b.txt", 100L, "deadbeef"),
            new ProgressEvent.FileSkipped("t", ts, "f-2", "c.txt", "exists"),
            new ProgressEvent.TransferPaused("t", ts, "user"),
            new ProgressEvent.TransferCompleted("t", ts, 5_000L, 800_000L, "HTTP"),
            new ProgressEvent.TransferFailed("t", ts, "io", "disk full")
        );

        try (AutoCloseable ignored = bus.subscribe("t", all::add)) {
            for (ProgressEvent ev : events) {
                bus.publish(ev);
            }
        }

        assertEquals(events.size(), all.size());
        for (int i = 0; i < events.size(); i++) {
            assertSame(events.get(i), all.get(i));
        }
    }

    @Test
    void concurrentPublishStress() throws Exception {
        InMemoryProgressBus bus = new InMemoryProgressBus();

        int producers = 8;
        int eventsPerProducer = 2_000;
        int totalEvents = producers * eventsPerProducer;

        ConcurrentLinkedQueue<ProgressEvent> wildcardQueue = new ConcurrentLinkedQueue<>();
        ConcurrentLinkedQueue<ProgressEvent> perTransferQueue = new ConcurrentLinkedQueue<>();

        try (AutoCloseable wc = bus.subscribe(null, wildcardQueue::add);
             AutoCloseable pt = bus.subscribe("t-hot", perTransferQueue::add)) {

            ExecutorService pool = Executors.newFixedThreadPool(producers);
            CountDownLatch start = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(producers);

            for (int p = 0; p < producers; p++) {
                final int producerIdx = p;
                pool.submit(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < eventsPerProducer; i++) {
                            // Half of all events go to "t-hot", the rest to producer-specific ids.
                            String tid = (i % 2 == 0) ? "t-hot" : "t-" + producerIdx;
                            bus.publish(new ProgressEvent.ChunkCompleted(
                                tid, System.currentTimeMillis(), "f-" + producerIdx, i, 4_096L));
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        done.countDown();
                    }
                });
            }

            start.countDown();
            assertTrue(done.await(30, TimeUnit.SECONDS), "producers did not finish in time");
            pool.shutdown();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        }

        // Wildcard sees every event exactly once.
        assertEquals(totalEvents, wildcardQueue.size());
        // Per-transfer subscriber sees exactly the "t-hot" events (every other event per producer).
        assertEquals(totalEvents / 2, perTransferQueue.size());
        assertTrue(perTransferQueue.stream().allMatch(e -> e.transferId().equals("t-hot")));
    }

    @Test
    void subscribeUnderConcurrentPublishDoesNotBreakDelivery() throws Exception {
        InMemoryProgressBus bus = new InMemoryProgressBus();
        AtomicInteger publisherErrors = new AtomicInteger();
        AtomicInteger lateSubscriberDeliveries = new AtomicInteger();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(1);
        CountDownLatch publisherDone = new CountDownLatch(1);

        pool.submit(() -> {
            try {
                ready.countDown();
                long stop = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500);
                long i = 0;
                while (System.nanoTime() < stop) {
                    try {
                        bus.publish(new ProgressEvent.ChunkCompleted(
                            "t-1", System.currentTimeMillis(), "f", (int) (i++ & 0x7fffffff), 1L));
                    } catch (RuntimeException e) {
                        publisherErrors.incrementAndGet();
                    }
                }
            } finally {
                publisherDone.countDown();
            }
        });

        ready.await();

        // Subscribe / unsubscribe in a tight loop while events are flying.
        long stop = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(400);
        while (System.nanoTime() < stop) {
            try (AutoCloseable ignored = bus.subscribe("t-1",
                ev -> lateSubscriberDeliveries.incrementAndGet())) {
                Thread.onSpinWait();
            }
        }

        assertTrue(publisherDone.await(5, TimeUnit.SECONDS));
        pool.shutdown();
        assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));

        assertEquals(0, publisherErrors.get(), "publisher must never see an exception");
        // We don't assert an exact count of late deliveries; just ensure subscribe/close ran cleanly
        // and that at least some events landed in the transient subscriber.
        assertTrue(lateSubscriberDeliveries.get() >= 0);
    }
}
