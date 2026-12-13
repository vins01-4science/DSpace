package org.dspace.testgraph.scheduler;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Exclusive, deadlock-avoiding acquisition of {@link ResourceDescriptor}s.
 *
 * <p>Every descriptor maps to one fair {@link ReentrantLock}. A request is
 * always served in the total order of {@link ResourceDescriptor}: callers that
 * ask for the same set in opposite order still acquire it in the same order, so
 * the classic lock-order inversion cannot happen <em>within one call</em>.
 * Acquisition is all-or-nothing: when a request fails (timeout, interrupt or a
 * runtime error) every lock already taken by that request is released before
 * the failure leaves the method.</p>
 *
 * <p>Interruptibility is explicit (the MF-10 defect was an uninterruptible
 * lock): acquisition uses {@link ReentrantLock#lockInterruptibly()} and, on
 * interrupt, releases the partially acquired locks, <strong>restores the
 * interrupt flag</strong> and then throws {@link InterruptedException}. This
 * deliberately differs from the usual "the caller decides" convention: the
 * flag is set when the exception leaves the method.</p>
 *
 * <p>Locks are reentrant per thread, like the underlying {@link ReentrantLock}:
 * a thread that already holds a resource may acquire it again, and every
 * {@link ResourceLock} handle must be closed exactly once. Overlapping handles
 * for the same resource in one thread therefore keep the resource held until
 * the outermost handle is closed. A handle must be closed by the thread that
 * acquired it. {@link #tryAcquire} is a non-blocking probe meant for tests and
 * diagnostics; because it uses {@link ReentrantLock#tryLock()} it may barge
 * ahead of queued waiters even though blocking acquisition is fair.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public final class ResourceLockManager {

    private final ConcurrentMap<ResourceDescriptor, ReentrantLock> locks =
            new ConcurrentHashMap<>();

    private ReentrantLock lockFor(ResourceDescriptor resource) {
        return locks.computeIfAbsent(resource, ignored -> new ReentrantLock(true));
    }

    /**
     * Deterministic acquisition order: sorted, deduplicated, non-empty.
     */
    static List<ResourceDescriptor> acquisitionOrder(ResourceDescriptor... resources) {
        Objects.requireNonNull(resources, "resources must not be null");
        if (resources.length == 0) {
            throw new IllegalArgumentException("at least one resource is required");
        }
        TreeSet<ResourceDescriptor> ordered = new TreeSet<>();
        for (ResourceDescriptor resource : resources) {
            Objects.requireNonNull(resource, "resources must not contain null elements");
            ordered.add(resource);
        }
        return List.copyOf(ordered);
    }

    /**
     * Acquires every requested resource, blocking until all are available.
     *
     * @throws InterruptedException when interrupted while waiting; already
     *     acquired locks are released and the interrupt flag is restored
     */
    public ResourceLock acquire(ResourceDescriptor... resources) throws InterruptedException {
        List<ResourceDescriptor> order = acquisitionOrder(resources);
        List<ReentrantLock> held = new ArrayList<>(order.size());
        try {
            for (ResourceDescriptor resource : order) {
                ReentrantLock lock = lockFor(resource);
                lock.lockInterruptibly();
                held.add(lock);
            }
        } catch (InterruptedException e) {
            releaseReverse(held);
            Thread.currentThread().interrupt();
            throw e;
        } catch (RuntimeException | Error e) {
            releaseReverse(held);
            throw e;
        }
        return new ResourceLock(order);
    }

    /**
     * Acquires every requested resource, giving up once {@code timeout} has
     * elapsed. A zero timeout is a single non-blocking attempt.
     *
     * @throws InterruptedException when interrupted while waiting; already
     *     acquired locks are released and the interrupt flag is restored
     * @throws TimeoutException when the deadline expires; already acquired
     *     locks are released
     */
    public ResourceLock acquire(Duration timeout, ResourceDescriptor... resources)
            throws InterruptedException, TimeoutException {
        Objects.requireNonNull(timeout, "timeout must not be null");
        if (timeout.isNegative()) {
            throw new IllegalArgumentException("timeout must not be negative");
        }
        List<ResourceDescriptor> order = acquisitionOrder(resources);
        long deadline = deadlineAfter(timeout);
        List<ReentrantLock> held = new ArrayList<>(order.size());
        try {
            for (ResourceDescriptor resource : order) {
                long remaining = Math.max(0L, deadline - System.nanoTime());
                ReentrantLock lock = lockFor(resource);
                if (!lock.tryLock(remaining, TimeUnit.NANOSECONDS)) {
                    throw new TimeoutException(
                            "timed out waiting for " + resource.displayName());
                }
                held.add(lock);
            }
        } catch (InterruptedException e) {
            releaseReverse(held);
            Thread.currentThread().interrupt();
            throw e;
        } catch (TimeoutException | RuntimeException | Error e) {
            releaseReverse(held);
            throw e;
        }
        return new ResourceLock(order);
    }

    /**
     * Non-blocking acquisition of the whole set: either every resource is
     * taken or none is.
     */
    public Optional<ResourceLock> tryAcquire(ResourceDescriptor... resources) {
        List<ResourceDescriptor> order = acquisitionOrder(resources);
        List<ReentrantLock> held = new ArrayList<>(order.size());
        for (ResourceDescriptor resource : order) {
            ReentrantLock lock = lockFor(resource);
            if (!lock.tryLock()) {
                releaseReverse(held);
                return Optional.empty();
            }
            held.add(lock);
        }
        return Optional.of(new ResourceLock(order));
    }

    /** True when any thread currently holds the resource. */
    public boolean isHeld(ResourceDescriptor resource) {
        Objects.requireNonNull(resource, "resource must not be null");
        ReentrantLock lock = locks.get(resource);
        return lock != null && lock.isLocked();
    }

    /** Number of threads queued on the resource, for diagnostics and tests. */
    public int queuedThreads(ResourceDescriptor resource) {
        Objects.requireNonNull(resource, "resource must not be null");
        ReentrantLock lock = locks.get(resource);
        return lock == null ? 0 : lock.getQueueLength();
    }

    private static long deadlineAfter(Duration timeout) {
        long now = System.nanoTime();
        long nanos;
        try {
            nanos = timeout.toNanos();
        } catch (ArithmeticException e) {
            return Long.MAX_VALUE;
        }
        return nanos > Long.MAX_VALUE - now ? Long.MAX_VALUE : now + nanos;
    }

    private static void releaseReverse(List<ReentrantLock> held) {
        for (int i = held.size() - 1; i >= 0; i--) {
            held.get(i).unlock();
        }
        held.clear();
    }

    /**
     * Handle for one successful acquisition. Closing it releases every
     * resource in reverse acquisition order; closing twice is a no-op.
     */
    public final class ResourceLock implements AutoCloseable {

        private final List<ResourceDescriptor> resources;
        private boolean released;

        private ResourceLock(List<ResourceDescriptor> resources) {
            this.resources = resources;
        }

        /** Resources held by this handle, in acquisition order. */
        public List<ResourceDescriptor> resources() {
            return resources;
        }

        public synchronized boolean isReleased() {
            return released;
        }

        @Override
        public synchronized void close() {
            if (released) {
                return;
            }
            released = true;
            for (int i = resources.size() - 1; i >= 0; i--) {
                lockFor(resources.get(i)).unlock();
            }
        }
    }
}
