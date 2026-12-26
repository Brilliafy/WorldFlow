package com.cleanroommc.worldflow.pipeline;

import net.minecraft.util.math.ChunkPos;

import java.util.ArrayDeque;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Non-blocking, strictly acyclic spatial region lock table inspired by C2ME's AsyncLock.
 *
 * <p>Footprint coordinates {@code (cx + dx, cz + dz)} for {@code dx, dz in [-radius, radius]}
 * are always acquired in strictly ascending canonical key order {@code (cx, cz)}. Contended
 * requests never block a worker thread, never spin, and never trigger thundering herds:
 * a request parks its continuation on the single first busy coordinate, and {@link #release}
 * hands ownership directly to the oldest waiting request (FIFO fairness, starvation-free).</p>
 *
 * <p>Empty slots are evicted immediately from the map on release (zero memory leak).</p>
 *
 * <p>Deadlock freedom proof: every active wait edge points from a request holding keys
 * {@code < k} to the owner of key {@code k}. Strict total order on keys guarantees the
 * wait-for graph is a DAG for any mix of radii and any core count (4..256+).</p>
 */
public final class AsyncRegionLock {

    public static final AsyncRegionLock INSTANCE = new AsyncRegionLock();

    private static final ConcurrentHashMap<Integer, AsyncRegionLock> BY_DIMENSION =
            new ConcurrentHashMap<>();

    /** Returns the isolated lock table for a dimension so DIM0/DIM-1/DIM1 never contend. */
    public static AsyncRegionLock forDim(int dimension) {
        if (dimension == 0) {
            return INSTANCE;
        }
        return BY_DIMENSION.computeIfAbsent(dimension, d -> new AsyncRegionLock());
    }

    public LockRequest acquire(int dimension, int centerX, int centerZ, int radius, Consumer<LockToken> onAcquired) {
        return forDim(dimension).acquire(centerX, centerZ, radius, onAcquired);
    }

    public LockToken tryAcquireImmediate(int dimension, int centerX, int centerZ, int radius) {
        return forDim(dimension).tryAcquireImmediate(centerX, centerZ, radius);
    }

    public void clearAllDimensions() {
        clear();
        for (AsyncRegionLock lock : BY_DIMENSION.values()) {
            lock.clear();
        }
        BY_DIMENSION.clear();
    }

    private final ConcurrentHashMap<Long, Slot> slots = new ConcurrentHashMap<>(1024, 0.75f, 64);

    // Per-thread iterative trampoline: guarantees O(1) stack depth when callbacks
    // release tokens synchronously (or acquire nested locks) inside onAcquired.
    private static final class DrainState {
        boolean active;
        final ArrayDeque<LockRequest> pendingAdvance = new ArrayDeque<>(16);
        final ArrayDeque<LockToken> readyCallbacks = new ArrayDeque<>(16);
    }

    private static final ThreadLocal<DrainState> DRAIN = ThreadLocal.withInitial(DrainState::new);

    // Lightweight contention/throughput telemetry
    public final AtomicLong totalAcquires = new AtomicLong();
    public final AtomicLong immediateAcquires = new AtomicLong();
    public final AtomicLong contendedAcquires = new AtomicLong();
    public final AtomicLong totalReleases = new AtomicLong();
    public final AtomicInteger activeTokens = new AtomicInteger();
    public final AtomicLong totalWaitNanos = new AtomicLong();
    public final AtomicLong maxWaitNanos = new AtomicLong();
    public final AtomicLong totalHoldNanos = new AtomicLong();
    public final AtomicLong maxHoldNanos = new AtomicLong();

    private static final class Slot {
        /** Non-null when exclusively owned by a writer. */
        LockRequest writer;
        /** Fast-path single active reader (zero allocation in the common case). */
        LockRequest singleReader;
        /** Overflow reader list only when 2+ concurrent readers share this slot. */
        ArrayDeque<LockRequest> extraReaders;
        final ArrayDeque<LockRequest> waiters = new ArrayDeque<>(4);

        Slot(LockRequest initial, boolean write) {
            if (write) {
                this.writer = initial;
            } else {
                this.singleReader = initial;
            }
        }

        boolean hasActiveReader() {
            return this.singleReader != null || (this.extraReaders != null && !this.extraReaders.isEmpty());
        }

        boolean hasReader(LockRequest req) {
            return this.singleReader == req || (this.extraReaders != null && this.extraReaders.contains(req));
        }

        void addReader(LockRequest req) {
            if (this.singleReader == null) {
                this.singleReader = req;
                return;
            }
            if (this.extraReaders == null) {
                this.extraReaders = new ArrayDeque<>(4);
            }
            this.extraReaders.addLast(req);
        }

        boolean removeReader(LockRequest req) {
            if (this.singleReader == req) {
                this.singleReader = (this.extraReaders != null && !this.extraReaders.isEmpty())
                        ? this.extraReaders.pollFirst() : null;
                return true;
            }
            return this.extraReaders != null && this.extraReaders.remove(req);
        }

        boolean isIdle() {
            return this.writer == null && !hasActiveReader();
        }
    }

    /** Immutable aggregated telemetry snapshot across all dimension lock tables. */
    public static final class MetricsSnapshot {
        public final long totalAcquires;
        public final long immediateAcquires;
        public final long contendedAcquires;
        public final long totalReleases;
        public final int activeTokens;
        public final int activeSlots;
        public final long maxWaitNanos;
        public final long totalHoldNanos;
        public final long maxHoldNanos;

        MetricsSnapshot(long totalAcquires, long immediateAcquires, long contendedAcquires,
                        long totalReleases, int activeTokens, int activeSlots,
                        long maxWaitNanos, long totalHoldNanos, long maxHoldNanos) {
            this.totalAcquires = totalAcquires;
            this.immediateAcquires = immediateAcquires;
            this.contendedAcquires = contendedAcquires;
            this.totalReleases = totalReleases;
            this.activeTokens = activeTokens;
            this.activeSlots = activeSlots;
            this.maxWaitNanos = maxWaitNanos;
            this.totalHoldNanos = totalHoldNanos;
            this.maxHoldNanos = maxHoldNanos;
        }
    }

    public static MetricsSnapshot aggregateMetrics() {
        long acq = INSTANCE.totalAcquires.get();
        long imm = INSTANCE.immediateAcquires.get();
        long cont = INSTANCE.contendedAcquires.get();
        long rel = INSTANCE.totalReleases.get();
        int tok = INSTANCE.activeTokens.get();
        int slotsCount = INSTANCE.slots.size();
        long waitMax = INSTANCE.maxWaitNanos.get();
        long holdTot = INSTANCE.totalHoldNanos.get();
        long holdMax = INSTANCE.maxHoldNanos.get();
        for (AsyncRegionLock lock : BY_DIMENSION.values()) {
            acq += lock.totalAcquires.get();
            imm += lock.immediateAcquires.get();
            cont += lock.contendedAcquires.get();
            rel += lock.totalReleases.get();
            tok += lock.activeTokens.get();
            slotsCount += lock.slots.size();
            waitMax = Math.max(waitMax, lock.maxWaitNanos.get());
            holdTot += lock.totalHoldNanos.get();
            holdMax = Math.max(holdMax, lock.maxHoldNanos.get());
        }
        return new MetricsSnapshot(acq, imm, cont, rel, tok, slotsCount, waitMax, holdTot, holdMax);
    }

    /** Handle representing exclusive ownership of a sorted chunk-coordinate footprint. */
    public static final class LockToken {
        final AsyncRegionLock table;
        final LockRequest request;
        final long[] coords;
        final int centerX;
        final int centerZ;
        final int radius;
        final long acquiredAtNanos;
        final AtomicBoolean released = new AtomicBoolean(false);

        LockToken(AsyncRegionLock table, LockRequest request, long[] coords, int centerX, int centerZ, int radius) {
            this.table = table;
            this.request = request;
            this.coords = coords;
            this.centerX = centerX;
            this.centerZ = centerZ;
            this.radius = radius;
            this.acquiredAtNanos = System.nanoTime();
            if (request != null) {
                long wait = this.acquiredAtNanos - request.submittedAtNanos;
                if (wait > 0L) {
                    table.totalWaitNanos.addAndGet(wait);
                    table.maxWaitNanos.accumulateAndGet(wait, Math::max);
                }
            }
        }

        public int getCenterX() {
            return this.centerX;
        }

        public int getCenterZ() {
            return this.centerZ;
        }

        public int getRadius() {
            return this.radius;
        }

        public long[] getCoords() {
            return this.coords;
        }

        public boolean isReleased() {
            return this.released.get();
        }

        public void release() {
            if (this.released.compareAndSet(false, true)) {
                this.table.releaseToken(this);
            }
        }
    }

    /** Cancellable pending/active acquisition request. */
    public static final class LockRequest {
        final int centerX;
        final int centerZ;
        final int radius;
        final long[] coords;
        /** Per-coordinate mode: true = exclusive WRITE, false = shared READ. Null means all WRITE. */
        final boolean[] writeModes;
        final Consumer<LockToken> onAcquired;
        /** 0 = PENDING, 1 = CANCELLED, 2 = FIRING. Single-CAS linearizable handoff. */
        final AtomicInteger state = new AtomicInteger(0);
        final AtomicBoolean completed = new AtomicBoolean(false);
        final long submittedAtNanos = System.nanoTime();
        /** Only accessed while holding the CHM bin lock of the current coordinate or single driver. */
        int nextIndex = 0;

        LockRequest(int centerX, int centerZ, int radius, long[] coords, boolean[] writeModes, Consumer<LockToken> onAcquired) {
            this.centerX = centerX;
            this.centerZ = centerZ;
            this.radius = radius;
            this.coords = coords;
            this.writeModes = writeModes;
            this.onAcquired = onAcquired;
        }

        boolean isWrite(int idx) {
            return this.writeModes == null || this.writeModes[idx];
        }

        /** Cancels a pending acquisition; if ownership was already handed off, caller must release via callback check. */
        public void cancel() {
            this.state.compareAndSet(0, 1);
        }

        /**
         * Linearizable cancel: returns {@code true} iff this call transitioned the request from
         * PENDING to CANCELLED (guaranteeing {@code onAcquired} will never run).
         */
        public boolean tryCancel() {
            return this.state.compareAndSet(0, 1);
        }

        public boolean isCancelled() {
            return this.state.get() == 1;
        }

        public boolean isCompleted() {
            return this.completed.get();
        }
    }

    /** Canonical strictly-increasing key comparator: signed (cx, cz) with biased low bits. */
    public static long canonicalKey(int cx, int cz) {
        return (((long) cx) << 32) | ((cz ^ Integer.MIN_VALUE) & 0xFFFFFFFFL);
    }

    /** Build sorted footprint array of length (2*radius+1)^2 — already strictly ascending, no sort needed. */
    public static long[] buildSortedFootprint(int centerX, int centerZ, int radius) {
        int r = Math.max(0, radius);
        int side = (r << 1) + 1;
        long[] coords = new long[side * side];
        int i = 0;
        for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) {
                coords[i++] = canonicalKey(centerX + dx, centerZ + dz);
            }
        }
        return coords;
    }

    /** Build write-mode array matching {@link #buildSortedFootprint}: WRITE center only, READ neighbors. */
    public static boolean[] buildLightWriteModes(int radius) {
        int r = Math.max(0, radius);
        int side = (r << 1) + 1;
        boolean[] modes = new boolean[side * side];
        int centerIdx = (side * side) >> 1;
        modes[centerIdx] = true;
        return modes;
    }

    /**
     * Request non-blocking exclusive ownership of {@code [centerX-r..centerX+r] x [centerZ-r..centerZ+r]}.
     *
     * <p>Note: {@code onAcquired} may run synchronously on the caller's thread if uncontended,
     * OR on whichever thread releases the last blocking coordinate. Keep {@code onAcquired}
     * fast (e.g., enqueueing work onto {@link StageExecutors#worldGenPool()}).</p>
     *
     * <p>Callers MUST call {@link LockToken#release()} in a {@code finally} block when done.</p>
     */
    public LockRequest acquire(int centerX, int centerZ, int radius, Consumer<LockToken> onAcquired) {
        return acquireInternal(centerX, centerZ, radius, null, onAcquired);
    }

    /**
     * Asymmetric RW acquisition for {@code LIGHT}: exclusive {@code WRITE} on center {@code (centerX, centerZ)}
     * and shared {@code READ} on all surrounding neighbors within {@code radius}. Lets LIGHT passes at
     * Chebyshev distance 2 share READ neighbors concurrently (2.25x-6.25x more parallelism than exclusive r=1/r=2).
     */
    public LockRequest acquireLight(int dimension, int centerX, int centerZ, int radius, Consumer<LockToken> onAcquired) {
        return forDim(dimension).acquireInternal(centerX, centerZ, radius, buildLightWriteModes(radius), onAcquired);
    }

    public LockToken tryAcquireLightImmediate(int dimension, int centerX, int centerZ, int radius) {
        return forDim(dimension).tryAcquireImmediateInternal(centerX, centerZ, radius, buildLightWriteModes(radius));
    }

    private LockRequest acquireInternal(int centerX, int centerZ, int radius, boolean[] writeModes, Consumer<LockToken> onAcquired) {
        if (onAcquired == null) {
            throw new IllegalArgumentException("onAcquired must not be null");
        }
        long[] coords = buildSortedFootprint(centerX, centerZ, radius);
        LockRequest req = new LockRequest(centerX, centerZ, Math.max(0, radius), coords, writeModes, onAcquired);
        this.totalAcquires.incrementAndGet();
        DrainState state = DRAIN.get();
        boolean immediate = advanceOne(req, state);
        if (immediate) {
            this.immediateAcquires.incrementAndGet();
        } else {
            this.contendedAcquires.incrementAndGet();
        }
        if (!state.active) {
            drain(state);
        }
        return req;
    }

    /** Attempt immediate non-blocking acquisition without registering a waiter on contention. */
    public LockToken tryAcquireImmediate(int centerX, int centerZ, int radius) {
        return tryAcquireImmediateInternal(centerX, centerZ, radius, null);
    }

    private LockToken tryAcquireImmediateInternal(int centerX, int centerZ, int radius, boolean[] writeModes) {
        long[] coords = buildSortedFootprint(centerX, centerZ, radius);
        LockRequest req = new LockRequest(centerX, centerZ, Math.max(0, radius), coords, writeModes, t -> {});
        boolean[] claimed = new boolean[coords.length];
        for (int i = 0; i < coords.length; i++) {
            final int idx = i;
            final boolean wantWrite = req.isWrite(idx);
            this.slots.compute(coords[i], (k, slot) -> {
                if (slot == null) {
                    claimed[idx] = true;
                    return new Slot(req, wantWrite);
                }
                if (!wantWrite && slot.writer == null && slot.waiters.isEmpty()) {
                    slot.addReader(req);
                    claimed[idx] = true;
                }
                return slot;
            });
            if (!claimed[idx]) {
                // Roll back anything claimed so far, waking any waiter that attached mid-probe.
                DrainState state = DRAIN.get();
                for (int j = i - 1; j >= 0; j--) {
                    releaseSingleCoordinate(coords[j], req, req.isWrite(j), state.pendingAdvance);
                }
                if (!state.active && !state.pendingAdvance.isEmpty()) {
                    drain(state);
                }
                return null;
            }
        }
        this.totalAcquires.incrementAndGet();
        this.immediateAcquires.incrementAndGet();
        this.activeTokens.incrementAndGet();
        return new LockToken(this, req, coords, centerX, centerZ, Math.max(0, radius));
    }

    /**
     * Advances {@code req} through remaining coordinates in ascending canonical order.
     * Any woken waiters or ready callbacks are appended to {@code state} so stack depth
     * remains strictly O(1) under synchronous release chaining.
     *
     * @return true if all coordinates were acquired on this call (or cancelled before firing).
     */
    private boolean advanceOne(LockRequest req, DrainState state) {
        while (req.nextIndex < req.coords.length) {
            if (req.isCancelled()) {
                // Release any coordinates already handed off to req.
                int owned = req.nextIndex;
                req.nextIndex = 0;
                for (int i = owned - 1; i >= 0; i--) {
                    releaseSingleCoordinate(req.coords[i], req, req.isWrite(i), state.pendingAdvance);
                }
                req.completed.set(true);
                return true;
            }
            final int idx = req.nextIndex;
            final boolean wantWrite = req.isWrite(idx);
            long key = req.coords[idx];
            final boolean[] acquired = new boolean[1];
            this.slots.compute(key, (k, slot) -> {
                if (slot == null) {
                    acquired[0] = true;
                    return new Slot(req, wantWrite);
                }
                if (wantWrite ? (slot.writer == req) : slot.hasReader(req)) {
                    acquired[0] = true;
                    return slot;
                }
                // Shared reader may join active readers only when no waiter is queued (strict FIFO writer fairness).
                if (!wantWrite && slot.writer == null && slot.waiters.isEmpty()) {
                    slot.addReader(req);
                    acquired[0] = true;
                    return slot;
                }
                slot.waiters.addLast(req);
                return slot;
            });
            if (!acquired[0]) {
                return false;
            }
            req.nextIndex++;
        }

        // All coordinates owned!
        if (!req.completed.compareAndSet(false, true)) {
            return true;
        }
        LockToken token = new LockToken(this, req, req.coords, req.centerX, req.centerZ, req.radius);
        this.activeTokens.incrementAndGet();
        state.readyCallbacks.addLast(token);
        return true;
    }

    private void drain(DrainState state) {
        state.active = true;
        Throwable firstError = null;
        try {
            while (true) {
                LockToken ready = state.readyCallbacks.pollFirst();
                if (ready != null) {
                    if (!ready.request.state.compareAndSet(0, 2)) {
                        releaseTokenNoDrain(ready, state.pendingAdvance);
                        continue;
                    }
                    try {
                        ready.request.onAcquired.accept(ready);
                    } catch (Throwable t) {
                        // Never leak a LockToken if the callback throws while submitting!
                        releaseTokenNoDrain(ready, state.pendingAdvance);
                        if (firstError == null) {
                            firstError = t;
                        } else {
                            firstError.addSuppressed(t);
                        }
                    }
                    continue;
                }
                LockRequest next = state.pendingAdvance.pollFirst();
                if (next != null) {
                    try {
                        advanceOne(next, state);
                    } catch (Throwable t) {
                        if (firstError == null) {
                            firstError = t;
                        } else {
                            firstError.addSuppressed(t);
                        }
                    }
                    continue;
                }
                break;
            }
        } finally {
            state.active = false;
        }
        if (firstError != null) {
            rethrowUnchecked(firstError);
        }
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> void rethrowUnchecked(Throwable t) throws E {
        throw (E) t;
    }

    private void releaseToken(LockToken token) {
        long hold = System.nanoTime() - token.acquiredAtNanos;
        if (hold > 0L) {
            this.totalHoldNanos.addAndGet(hold);
            this.maxHoldNanos.accumulateAndGet(hold, Math::max);
        }
        this.totalReleases.incrementAndGet();
        this.activeTokens.decrementAndGet();
        DrainState state = DRAIN.get();
        releaseCoords(token, state.pendingAdvance);
        if (!state.active) {
            drain(state);
        }
    }

    private void releaseTokenNoDrain(LockToken token, ArrayDeque<LockRequest> woken) {
        if (token.released.compareAndSet(false, true)) {
            this.totalReleases.incrementAndGet();
            this.activeTokens.decrementAndGet();
            releaseCoords(token, woken);
        }
    }

    private void releaseCoords(LockToken token, ArrayDeque<LockRequest> woken) {
        long[] coords = token.coords;
        LockRequest req = token.request;
        for (int i = coords.length - 1; i >= 0; i--) {
            releaseSingleCoordinate(coords[i], req, req == null || req.isWrite(i), woken);
        }
    }

    private void releaseSingleCoordinate(long key, LockRequest expectedOwner, boolean wasWrite, ArrayDeque<LockRequest> woken) {
        this.slots.computeIfPresent(key, (k, slot) -> {
            if (wasWrite) {
                if (slot.writer != expectedOwner) {
                    WorldFlowAssertions.check(false,
                            "WF-ASSERT-LOCK writer mismatch releasing key=" + k + " expected=" + expectedOwner + " actual=" + slot.writer);
                    return slot;
                }
                slot.writer = null;
            } else {
                boolean removed = slot.removeReader(expectedOwner);
                if (!removed) {
                    WorldFlowAssertions.check(false,
                            "WF-ASSERT-LOCK reader mismatch releasing key=" + k + " expected=" + expectedOwner);
                    return slot;
                }
            }
            // If readers are still active, wait until the last reader leaves before waking head waiter.
            if (!slot.isIdle()) {
                return slot;
            }
            // Hand ownership to FIFO waiter(s): either one writer OR a contiguous batch of readers.
            boolean grantedReader = false;
            while (!slot.waiters.isEmpty()) {
                LockRequest head = slot.waiters.peekFirst();
                if (head == null || head.isCancelled() || head.completed.get()) {
                    slot.waiters.pollFirst();
                    if (head != null && head.nextIndex > 0 && !head.completed.get()) {
                        if (grantedReader) {
                            // Let reader batch finish first; put cancelled partial owner back.
                            slot.waiters.addFirst(head);
                            break;
                        }
                        boolean headWrite = head.isWrite(head.nextIndex);
                        head.nextIndex++;
                        if (headWrite) {
                            slot.writer = head;
                        } else {
                            slot.addReader(head);
                        }
                        woken.addLast(head);
                        return slot;
                    }
                    if (head != null) {
                        head.completed.set(true);
                    }
                    continue;
                }
                boolean headWrite = head.isWrite(head.nextIndex);
                if (headWrite) {
                    if (grantedReader) {
                        break;
                    }
                    slot.waiters.pollFirst();
                    slot.writer = head;
                    head.nextIndex++;
                    woken.addLast(head);
                    return slot;
                } else {
                    slot.waiters.pollFirst();
                    slot.addReader(head);
                    head.nextIndex++;
                    woken.addLast(head);
                    grantedReader = true;
                }
            }
            return slot.isIdle() ? null : slot;
        });
    }

    public int getActiveSlotCount() {
        int total = this.slots.size();
        for (AsyncRegionLock lock : BY_DIMENSION.values()) {
            total += lock.slots.size();
        }
        return total;
    }

    public void clear() {
        this.slots.clear();
        this.activeTokens.set(0);
    }

    /** Convenience helper: convert standard ChunkPos.asLong (x low, z high) to canonical key. */
    public static long fromChunkPos(ChunkPos pos) {
        return canonicalKey(pos.x, pos.z);
    }
}
