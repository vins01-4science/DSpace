package org.dspace.testgraph.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;

/**
 * Tests for {@link ResourceLockManager}: cross-thread exclusivity,
 * deterministic ordering, deadlock freedom, fairness, timeout and interrupt
 * semantics.
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
class ResourceLockManagerTest {

    private static final ResourceDescriptor SCHEMA_A = ResourceDescriptor.databaseSchema("a");
    private static final ResourceDescriptor SCHEMA_B = ResourceDescriptor.databaseSchema("b");
    private static final ResourceDescriptor PORT = ResourceDescriptor.fixedPort(8080);

    private static void awaitCondition(BooleanSupplier condition, String message) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                fail(message);
            }
            Thread.onSpinWait();
        }
    }

    private static Thread start(String name, Runnable body) {
        Thread thread = new Thread(body, name);
        thread.start();
        return thread;
    }

    @Test
    void acquireIsExclusiveAcrossThreads() throws Exception {
        ResourceLockManager manager = new ResourceLockManager();
        CountDownLatch acquired = new CountDownLatch(1);

        try (ResourceLockManager.ResourceLock held = manager.acquire(SCHEMA_A)) {
            Thread waiter = start("waiter", () -> {
                try (ResourceLockManager.ResourceLock ignored = manager.acquire(SCHEMA_A)) {
                    acquired.countDown();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });

            awaitCondition(() -> manager.queuedThreads(SCHEMA_A) == 1, "the waiter must queue on the held resource");
            assertEquals(1, acquired.getCount(), "the waiter must not enter while the resource is held");
            assertTrue(manager.isHeld(SCHEMA_A));

            held.close();
            assertTrue(acquired.await(10, TimeUnit.SECONDS), "the waiter must acquire after release");
            waiter.join(10_000);
            assertFalse(waiter.isAlive());
        }
    }

    @Test
    void tryAcquireIsNonBlockingAndReleasesPartialAcquisitions() throws Exception {
        ResourceLockManager manager = new ResourceLockManager();
        CountDownLatch holderHolds = new CountDownLatch(1);
        CountDownLatch releaseHolder = new CountDownLatch(1);

        Thread holder = start("holder", () -> {
            // Hold B, the second resource in acquisition order, so a request for
            // (A, B) takes A first and then fails on B: the partial path.
            try (ResourceLockManager.ResourceLock ignored = manager.acquire(SCHEMA_B)) {
                holderHolds.countDown();
                releaseHolder.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });

        assertTrue(holderHolds.await(10, TimeUnit.SECONDS));
        try {
            assertTrue(manager.tryAcquire(SCHEMA_B).isEmpty());

            Optional<ResourceLockManager.ResourceLock> both = manager.tryAcquire(SCHEMA_A, SCHEMA_B);
            assertTrue(both.isEmpty());
            assertFalse(manager.isHeld(SCHEMA_A),
                    "a failed tryAcquire must release the locks it already took");
            assertTrue(manager.isHeld(SCHEMA_B), "the holder keeps B");

            try (ResourceLockManager.ResourceLock free = manager.tryAcquire(SCHEMA_A).orElseThrow()) {
                assertTrue(manager.isHeld(SCHEMA_A));
            }
        } finally {
            releaseHolder.countDown();
            holder.join(10_000);
        }

        try (ResourceLockManager.ResourceLock free = manager.tryAcquire(SCHEMA_B).orElseThrow()) {
            assertTrue(manager.isHeld(SCHEMA_B));
        }
    }

    @Test
    void acquisitionOrderIsDeterministicAndDeduplicated() {
        List<ResourceDescriptor> order =
                ResourceLockManager.acquisitionOrder(PORT, SCHEMA_B, SCHEMA_A, PORT);

        assertEquals(List.of(SCHEMA_A, SCHEMA_B, PORT), order);
    }

    @Test
    void oppositeRequestOrdersDoNotDeadlock() {
        ResourceLockManager manager = new ResourceLockManager();
        ExecutorService executor = Executors.newFixedThreadPool(2);
        int rounds = 50;
        CyclicBarrier barrier = new CyclicBarrier(2);
        try {
            Future<?> forward = executor.submit(() -> {
                for (int i = 0; i < rounds; i++) {
                    try {
                        barrier.await(10, TimeUnit.SECONDS);
                        try (ResourceLockManager.ResourceLock ignored =
                                     manager.acquire(SCHEMA_A, PORT)) {
                            // hold both for one round
                        }
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                }
            });
            Future<?> backward = executor.submit(() -> {
                for (int i = 0; i < rounds; i++) {
                    try {
                        barrier.await(10, TimeUnit.SECONDS);
                        try (ResourceLockManager.ResourceLock ignored =
                                     manager.acquire(PORT, SCHEMA_A)) {
                            // hold both for one round
                        }
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                }
            });

            assertTimeoutPreemptively(Duration.ofSeconds(30), () -> {
                forward.get(30, TimeUnit.SECONDS);
                backward.get(30, TimeUnit.SECONDS);
            });
        } finally {
            executor.shutdownNow();
        }
        assertFalse(manager.isHeld(SCHEMA_A));
        assertFalse(manager.isHeld(PORT));
    }

    @Test
    void interruptDuringAcquisitionRestoresFlagAndReleasesHeldLocks() throws Exception {
        ResourceLockManager manager = new ResourceLockManager();
        AtomicBoolean flagAfterCatch = new AtomicBoolean();
        AtomicReference<Throwable> unexpected = new AtomicReference<>();
        CountDownLatch workerDone = new CountDownLatch(1);

        try (ResourceLockManager.ResourceLock blocker = manager.acquire(SCHEMA_B)) {
            Thread worker = start("interrupted-acquirer", () -> {
                try {
                    manager.acquire(SCHEMA_A, SCHEMA_B);
                    unexpected.set(new AssertionError("acquisition must not succeed while B is held"));
                } catch (InterruptedException e) {
                    flagAfterCatch.set(Thread.currentThread().isInterrupted());
                    Thread.interrupted();
                } catch (Throwable t) {
                    unexpected.set(t);
                } finally {
                    workerDone.countDown();
                }
            });

            awaitCondition(
                    () -> manager.isHeld(SCHEMA_A) && manager.queuedThreads(SCHEMA_B) == 1,
                    "the worker must hold A while queueing on B");
            worker.interrupt();

            assertTrue(workerDone.await(10, TimeUnit.SECONDS), "an interrupted acquisition must abort");
            worker.join(10_000);
            assertNull(unexpected.get());
            assertTrue(flagAfterCatch.get(), "the interrupt flag must be restored before the exception leaves");
            assertFalse(manager.isHeld(SCHEMA_A), "a partially acquired lock must be released on interrupt");
            assertTrue(manager.isHeld(SCHEMA_B), "the blocker still owns B");
        }
        assertFalse(manager.isHeld(SCHEMA_B));
    }

    @Test
    void holdAndWaitInversionFailsFastAndReleasesPartialAcquisitions() throws Exception {
        ResourceLockManager manager = new ResourceLockManager();
        CountDownLatch portHeld = new CountDownLatch(1);
        CountDownLatch startInvertedAcquire = new CountDownLatch(1);
        AtomicReference<Throwable> outcome = new AtomicReference<>();
        ExecutorService second = Executors.newSingleThreadExecutor();
        Thread first = null;

        try {
            Future<?> inverted = second.submit(() -> {
                try (ResourceLockManager.ResourceLock ignored = manager.acquire(PORT)) {
                    portHeld.countDown();
                    startInvertedAcquire.await();
                    try (ResourceLockManager.ResourceLock ignoredBoth =
                                 manager.acquire(SCHEMA_A, SCHEMA_B)) {
                        outcome.set(new AssertionError("the inverted acquisition must not block or succeed"));
                    } catch (IllegalStateException e) {
                        outcome.set(e);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });

            assertTrue(portHeld.await(10, TimeUnit.SECONDS));
            first = start("first", () -> {
                try (ResourceLockManager.ResourceLock ignored = manager.acquire(SCHEMA_B)) {
                    try (ResourceLockManager.ResourceLock ignoredPort = manager.acquire(PORT)) {
                        // held until the inverted acquire below resolves
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            awaitCondition(() -> manager.queuedThreads(PORT) == 1,
                    "the first thread must hold B and wait for PORT");
            startInvertedAcquire.countDown();

            inverted.get(10, TimeUnit.SECONDS);
            assertTrue(outcome.get() instanceof IllegalStateException,
                    "an inversion across acquire calls must fail fast, got " + outcome.get());
            assertTrue(outcome.get().getMessage().contains("inversion"),
                    "the failure must explain the inversion: " + outcome.get().getMessage());
            assertFalse(manager.isHeld(SCHEMA_A),
                    "A acquired before the inversion must be released");
        } finally {
            second.shutdownNow();
            if (first != null) {
                first.interrupt();
                first.join(10_000);
            }
        }

        assertFalse(manager.isHeld(SCHEMA_A));
        assertFalse(manager.isHeld(SCHEMA_B));
        assertFalse(manager.isHeld(PORT));
    }

    @Test
    void closeFromForeignThreadFailsWithoutLosingTheLock() throws Exception {
        ResourceLockManager manager = new ResourceLockManager();
        ResourceLockManager.ResourceLock lock = manager.acquire(SCHEMA_A);
        ExecutorService foreign = Executors.newSingleThreadExecutor();

        try {
            Future<?> close = foreign.submit(lock::close);
            java.util.concurrent.ExecutionException thrown =
                    assertThrows(java.util.concurrent.ExecutionException.class,
                            () -> close.get(10, TimeUnit.SECONDS));
            assertTrue(thrown.getCause() instanceof IllegalMonitorStateException,
                    "closing from a foreign thread must be rejected, got " + thrown.getCause());
            assertFalse(lock.isReleased(), "a rejected close must not mark the handle released");
            assertTrue(manager.isHeld(SCHEMA_A), "a rejected close must not release the lock");
        } finally {
            foreign.shutdownNow();
        }

        lock.close();
        assertTrue(lock.isReleased());
        assertFalse(manager.isHeld(SCHEMA_A));
    }

    @Test
    void deadlineSaturatesInsteadOfOverflowing() {
        assertEquals(100L, ResourceLockManager.deadlineAfter(-100L, Duration.ofNanos(200L)));
        assertEquals(Long.MAX_VALUE,
                ResourceLockManager.deadlineAfter(Long.MAX_VALUE - 10, Duration.ofNanos(100)));
        assertEquals(-100L + Long.MAX_VALUE,
                ResourceLockManager.deadlineAfter(-100L, Duration.ofNanos(Long.MAX_VALUE)));
        assertEquals(Long.MAX_VALUE,
                ResourceLockManager.deadlineAfter(0L, Duration.ofSeconds(Long.MAX_VALUE)));
    }

    @Test
    void timeoutReleasesPartiallyAcquiredLocks() throws Exception {
        ResourceLockManager manager = new ResourceLockManager();
        CountDownLatch blockerHolds = new CountDownLatch(1);
        CountDownLatch releaseBlocker = new CountDownLatch(1);

        Thread blocker = start("blocker", () -> {
            try (ResourceLockManager.ResourceLock ignored = manager.acquire(SCHEMA_B)) {
                blockerHolds.countDown();
                releaseBlocker.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });

        assertTrue(blockerHolds.await(10, TimeUnit.SECONDS));
        try {
            assertThrows(
                    TimeoutException.class,
                    () -> manager.acquire(Duration.ofMillis(100), SCHEMA_A, SCHEMA_B));
            assertFalse(manager.isHeld(SCHEMA_A), "A must be released after the timeout on B");
        } finally {
            releaseBlocker.countDown();
            blocker.join(10_000);
        }
        assertFalse(manager.isHeld(SCHEMA_B));
    }

    @Test
    void fairReleaseServesQueuedThreadsInRequestOrder() throws Exception {
        ResourceLockManager manager = new ResourceLockManager();
        List<String> order = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch firstHolds = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        CountDownLatch secondAcquired = new CountDownLatch(1);

        try (ResourceLockManager.ResourceLock held = manager.acquire(SCHEMA_A)) {
            Thread first = start("first-waiter", () -> {
                try (ResourceLockManager.ResourceLock ignored = manager.acquire(SCHEMA_A)) {
                    order.add("first");
                    firstHolds.countDown();
                    releaseFirst.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            awaitCondition(() -> manager.queuedThreads(SCHEMA_A) == 1, "the first waiter must queue");

            Thread second = start("second-waiter", () -> {
                try (ResourceLockManager.ResourceLock ignored = manager.acquire(SCHEMA_A)) {
                    order.add("second");
                    secondAcquired.countDown();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            awaitCondition(() -> manager.queuedThreads(SCHEMA_A) == 2, "the second waiter must queue");

            held.close();
            assertTrue(firstHolds.await(10, TimeUnit.SECONDS));
            assertEquals(1, secondAcquired.getCount(), "the second waiter must not overtake the first");
            releaseFirst.countDown();
            assertTrue(secondAcquired.await(10, TimeUnit.SECONDS));

            first.join(10_000);
            second.join(10_000);
        }
        assertEquals(List.of("first", "second"), order);
    }

    @Test
    void releaseIsIdempotentAndFreesEveryResource() throws Exception {
        ResourceLockManager manager = new ResourceLockManager();
        ResourceLockManager.ResourceLock lock = manager.acquire(SCHEMA_A, SCHEMA_B);
        assertTrue(manager.isHeld(SCHEMA_A));
        assertTrue(manager.isHeld(SCHEMA_B));

        lock.close();
        lock.close();

        assertTrue(lock.isReleased());
        assertFalse(manager.isHeld(SCHEMA_A));
        assertFalse(manager.isHeld(SCHEMA_B));
        try (ResourceLockManager.ResourceLock again = manager.tryAcquire(SCHEMA_A).orElseThrow()) {
            assertEquals(List.of(SCHEMA_A), again.resources());
        }
    }

    @Test
    void duplicateResourcesInOneRequestAreLockedOnce() throws Exception {
        ResourceLockManager manager = new ResourceLockManager();
        try (ResourceLockManager.ResourceLock lock = manager.acquire(SCHEMA_A, SCHEMA_A)) {
            assertEquals(List.of(SCHEMA_A), lock.resources());
            assertTrue(manager.isHeld(SCHEMA_A));
        }
        try (ResourceLockManager.ResourceLock again = manager.tryAcquire(SCHEMA_A).orElseThrow()) {
            assertEquals(List.of(SCHEMA_A), again.resources());
        }
    }

    @Test
    void rejectsEmptyAndNullRequests() {
        ResourceLockManager manager = new ResourceLockManager();
        assertThrows(IllegalArgumentException.class, () -> manager.acquire());
        assertThrows(NullPointerException.class, () -> manager.acquire((ResourceDescriptor) null));
        assertThrows(IllegalArgumentException.class, () -> manager.tryAcquire());
        assertThrows(NullPointerException.class, () -> manager.tryAcquire((ResourceDescriptor) null));
    }
}
