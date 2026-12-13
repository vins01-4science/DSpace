package org.dspace.testgraph.scheduler;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Exclusive acquisition of {@link ResourceDescriptor}s with deadlock detection.
 *
 * <p>Every descriptor maps to one fair {@link ReentrantLock}. A request is
 * always served in the total order of {@link ResourceDescriptor}: callers that
 * ask for the same set in opposite order still acquire it in the same order, so
 * the classic lock-order inversion cannot happen <em>within one call</em>.
 * Acquisition is all-or-nothing: when a request fails (timeout, interrupt, an
 * inversion or a runtime error) every lock already taken by that request is
 * released before the failure leaves the method.</p>
 *
 * <p>Holding a {@link ResourceLock} while acquiring more resources is allowed
 * only when the wait-for graph stays acyclic. The manager tracks the owner of
 * every held resource and what each thread is waiting for; when a new request
 * would close a cycle (T1 holds A and wants B while T2 holds B and wants A),
 * the acquisition that closes it fails fast with {@link IllegalStateException}
 * instead of blocking forever. Detection is reliable because every blocking
 * acquisition registers its wait edge before parking on the lock. The thread
 * that is not the one to close the cycle stays blocked until the other thread
 * releases its handle, which is why the failure message names both threads.</p>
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
 * acquired it: a close from another thread is rejected with
 * {@link IllegalMonitorStateException} before any state changes.
 * {@link #tryAcquire} is a non-blocking probe meant for tests and diagnostics;
 * because it uses {@link ReentrantLock#tryLock()} it may barge ahead of queued
 * waiters even though blocking acquisition is fair.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
public final class ResourceLockManager {

    private final ConcurrentMap<ResourceDescriptor, ReentrantLock> locks =
            new ConcurrentHashMap<>();

    /** Guards the ownership and wait-for bookkeeping used for inversion detection. */
    private final ReentrantLock bookkeeping = new ReentrantLock();

    private final Map<ResourceDescriptor, Thread> owners = new HashMap<>();
    private final Map<Thread, Map<ResourceDescriptor, Integer>> heldByThread = new HashMap<>();
    private final Map<Thread, Set<ResourceDescriptor>> waitingFor = new HashMap<>();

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
     * @throws IllegalStateException when the request would close a wait-for
     *     cycle with resources already held by other threads; already acquired
     *     locks are released
     */
    public ResourceLock acquire(ResourceDescriptor... resources) throws InterruptedException {
        List<ResourceDescriptor> order = acquisitionOrder(resources);
        List<ResourceDescriptor> held = new ArrayList<>(order.size());
        try {
            for (ResourceDescriptor resource : order) {
                acquireBlocking(resource);
                held.add(resource);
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
     * @throws IllegalStateException when the request would close a wait-for
     *     cycle; already acquired locks are released
     */
    public ResourceLock acquire(Duration timeout, ResourceDescriptor... resources)
            throws InterruptedException, TimeoutException {
        Objects.requireNonNull(timeout, "timeout must not be null");
        if (timeout.isNegative()) {
            throw new IllegalArgumentException("timeout must not be negative");
        }
        List<ResourceDescriptor> order = acquisitionOrder(resources);
        long deadline = deadlineAfter(timeout);
        List<ResourceDescriptor> held = new ArrayList<>(order.size());
        try {
            for (ResourceDescriptor resource : order) {
                long remaining = Math.max(0L, deadline - System.nanoTime());
                acquireTimed(resource, remaining);
                held.add(resource);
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
        List<ResourceDescriptor> held = new ArrayList<>(order.size());
        for (ResourceDescriptor resource : order) {
            ReentrantLock lock = lockFor(resource);
            if (lock.isHeldByCurrentThread()) {
                lock.lock();
                recordAcquired(resource);
                held.add(resource);
                continue;
            }
            if (!lock.tryLock()) {
                releaseReverse(held);
                return Optional.empty();
            }
            recordAcquired(resource);
            held.add(resource);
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

    private void acquireBlocking(ResourceDescriptor resource) throws InterruptedException {
        ReentrantLock lock = lockFor(resource);
        if (lock.isHeldByCurrentThread()) {
            lock.lock();
            recordAcquired(resource);
            return;
        }
        awaitTurn(resource);
        boolean acquired = false;
        try {
            lock.lockInterruptibly();
            acquired = true;
        } finally {
            finishWait(resource, acquired);
        }
    }

    private void acquireTimed(ResourceDescriptor resource, long remainingNanos)
            throws InterruptedException, TimeoutException {
        ReentrantLock lock = lockFor(resource);
        if (lock.isHeldByCurrentThread()) {
            lock.lock();
            recordAcquired(resource);
            return;
        }
        awaitTurn(resource);
        boolean acquired = false;
        try {
            if (!lock.tryLock(remainingNanos, TimeUnit.NANOSECONDS)) {
                throw new TimeoutException("timed out waiting for " + resource.displayName());
            }
            acquired = true;
        } finally {
            finishWait(resource, acquired);
        }
    }

    /**
     * Registers the wait edge, after refusing a request that would close a
     * cycle in the wait-for graph. Must be followed by {@link #finishWait}.
     */
    private void awaitTurn(ResourceDescriptor resource) {
        Thread current = Thread.currentThread();
        bookkeeping.lock();
        try {
            Thread owner = owners.get(resource);
            if (owner != null && owner != current && reaches(owner, current, new HashSet<>())) {
                throw new IllegalStateException(
                        "lock order inversion: thread '" + current.getName() + "' holds "
                                + describeHeld(current) + " and requested "
                                + resource.displayName() + ", held by '" + owner.getName()
                                + "' which is already waiting for a resource held by the requester");
            }
            waitingFor.computeIfAbsent(current, ignored -> new HashSet<>()).add(resource);
        } finally {
            bookkeeping.unlock();
        }
    }

    private void finishWait(ResourceDescriptor resource, boolean acquired) {
        Thread current = Thread.currentThread();
        bookkeeping.lock();
        try {
            Set<ResourceDescriptor> waits = waitingFor.get(current);
            if (waits != null) {
                waits.remove(resource);
                if (waits.isEmpty()) {
                    waitingFor.remove(current);
                }
            }
            if (acquired) {
                addHeld(current, resource);
            }
        } finally {
            bookkeeping.unlock();
        }
    }

    /** Depth-first search over wait-for edges: is {@code target} reachable from {@code from}? */
    private boolean reaches(Thread from, Thread target, Set<Thread> visited) {
        if (from == target) {
            return true;
        }
        if (!visited.add(from)) {
            return false;
        }
        Set<ResourceDescriptor> waits = waitingFor.get(from);
        if (waits == null) {
            return false;
        }
        for (ResourceDescriptor resource : waits) {
            Thread owner = owners.get(resource);
            if (owner != null && reaches(owner, target, visited)) {
                return true;
            }
        }
        return false;
    }

    private void recordAcquired(ResourceDescriptor resource) {
        bookkeeping.lock();
        try {
            addHeld(Thread.currentThread(), resource);
        } finally {
            bookkeeping.unlock();
        }
    }

    private void addHeld(Thread thread, ResourceDescriptor resource) {
        heldByThread
                .computeIfAbsent(thread, ignored -> new HashMap<>())
                .merge(resource, 1, Integer::sum);
        owners.put(resource, thread);
    }

    private void removeHeld(Thread thread, ResourceDescriptor resource) {
        Map<ResourceDescriptor, Integer> held = heldByThread.get(thread);
        if (held == null) {
            return;
        }
        Integer count = held.get(resource);
        if (count == null) {
            return;
        }
        if (count <= 1) {
            held.remove(resource);
            if (held.isEmpty()) {
                heldByThread.remove(thread);
            }
            owners.remove(resource, thread);
        } else {
            held.put(resource, count - 1);
        }
    }

    private String describeHeld(Thread thread) {
        Map<ResourceDescriptor, Integer> held = heldByThread.get(thread);
        if (held == null || held.isEmpty()) {
            return "no resources";
        }
        return held.keySet().stream()
                .map(ResourceDescriptor::displayName)
                .sorted()
                .toList()
                .toString();
    }

    /** Releases one hold, keeping ownership bookkeeping consistent with the lock. */
    private void release(ResourceDescriptor resource) {
        ReentrantLock lock = lockFor(resource);
        bookkeeping.lock();
        try {
            lock.unlock();
            removeHeld(Thread.currentThread(), resource);
        } finally {
            bookkeeping.unlock();
        }
    }

    private void releaseReverse(List<ResourceDescriptor> held) {
        for (int i = held.size() - 1; i >= 0; i--) {
            release(held.get(i));
        }
        held.clear();
    }

    private static long deadlineAfter(Duration timeout) {
        return deadlineAfter(System.nanoTime(), timeout);
    }

    static long deadlineAfter(long now, Duration timeout) {
        long nanos;
        try {
            nanos = timeout.toNanos();
        } catch (ArithmeticException e) {
            return Long.MAX_VALUE;
        }
        if (nanos <= 0) {
            return now;
        }
        // Saturating addition: comparing against Long.MAX_VALUE - nanos is safe
        // for a negative nanoTime reading, unlike Long.MAX_VALUE - now.
        if (now > Long.MAX_VALUE - nanos) {
            return Long.MAX_VALUE;
        }
        return now + nanos;
    }

    /**
     * Handle for one successful acquisition. Closing it releases every
     * resource in reverse acquisition order; closing twice is a no-op. Only
     * the acquiring thread may close it.
     */
    public final class ResourceLock implements AutoCloseable {

        private final List<ResourceDescriptor> resources;
        private final Thread owner;
        private boolean released;

        private ResourceLock(List<ResourceDescriptor> resources) {
            this.resources = resources;
            this.owner = Thread.currentThread();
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
            if (Thread.currentThread() != owner) {
                throw new IllegalMonitorStateException(
                        "resource lock acquired by '" + owner.getName()
                                + "' must be released by the same thread, not '"
                                + Thread.currentThread().getName() + "'");
            }
            for (int i = resources.size() - 1; i >= 0; i--) {
                release(resources.get(i));
            }
            released = true;
        }
    }
}
