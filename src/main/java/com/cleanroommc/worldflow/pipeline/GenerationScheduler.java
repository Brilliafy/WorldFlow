package com.cleanroommc.worldflow.pipeline;

import com.cleanroommc.worldflow.WorldFlow;
import com.cleanroommc.worldflow.config.ModConfig;
import com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.gen.ChunkProviderServer;
import com.cleanroommc.worldflow.pipeline.compat.CompatRegistry;
import com.cleanroommc.worldflow.pipeline.compat.GeneratorSafetyLevel;
import com.cleanroommc.worldflow.pipeline.isolation.WorkerGeneratorContext;
import com.cleanroommc.worldflow.pipeline.otg.OTGParallelContext;
import net.minecraft.world.gen.IChunkGenerator;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.IWorldGenerator;
import net.minecraftforge.fml.common.registry.GameRegistry;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Coordinates staged chunk generation dependencies, dedicated worker pool execution,
 * carver caching, backpressure, and deadlock detection/recovery.
 */
public class GenerationScheduler {

    private static final GenerationScheduler INSTANCE = new GenerationScheduler();

    private final Map<DimChunkKey, StatusHolder> inFlight = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicInteger carverInFlightCount =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private final java.util.concurrent.atomic.AtomicInteger fullTargetInFlightCount =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private final java.util.concurrent.atomic.AtomicInteger featuresDoneInFlightCount =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private static final long LIGHT_BARRIER_MAX_WAIT_NANOS = 10_000_000_000L;
    private static final long RLOCK_SLOW_HOLD_NANOS = 500_000_000L;
    private static final int PRIORITY_CONTINUATION_BOOST = 20_000;
    // Phase-aware admission: phase 0 first, then higher phases. Priority and submission time
    // break ties. Only admission uses this queue; worker tasks stay on the lock-free FJP.
    private final java.util.concurrent.PriorityBlockingQueue<StatusHolder> pendingRequestQueue =
            new PriorityBlockingQueue<>(256);
    private final java.util.concurrent.atomic.AtomicLong requestOrderSequence =
            new java.util.concurrent.atomic.AtomicLong(0);
    private final java.util.concurrent.atomic.AtomicLong fullPlanSequence =
            new java.util.concurrent.atomic.AtomicLong(0);
    private final java.util.concurrent.atomic.AtomicLong fullFeatureOrderSequence =
            new java.util.concurrent.atomic.AtomicLong(0);
    private final Map<Long, StatusHolder> planHoldersByOrder = new ConcurrentHashMap<>();
    private static final class ActiveWriter {
        final StatusHolder holder;
        final boolean isLight;

        ActiveWriter(StatusHolder holder, boolean isLight) {
            this.holder = holder;
            this.isLight = isLight;
        }
    }
    private final Map<Long, ActiveWriter> activeWriters = new ConcurrentHashMap<>();
    private final java.util.concurrent.PriorityBlockingQueue<StatusHolder> pendingCarverQueue =
            new java.util.concurrent.PriorityBlockingQueue<>(64);
    private final Map<DimChunkKey, StatusHolder> pendingRequests = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, Long> lastRescorePlayerChunk = new ConcurrentHashMap<>();
    /** Target chunks for the current headless batch, and retained terrain for their 3x3 lifetime. */
    private final Map<DimChunkKey, Boolean> batchTargets = new ConcurrentHashMap<>();
    private final Map<DimChunkKey, java.util.concurrent.atomic.AtomicInteger> batchStencilRefs = new ConcurrentHashMap<>();
    /** Earlier-phase batch targets that already completed/abandoned (never counted again). */
    private final java.util.Set<DimChunkKey> completedPhaseTargets = ConcurrentHashMap.newKeySet();
    /** Incremental refcounted 3x3 protection set for unload sweeps. */
    private final ConcurrentHashMap<Integer, ConcurrentHashMap<Long, java.util.concurrent.atomic.AtomicInteger>> protectedRefCounts = new ConcurrentHashMap<>();
    private final Map<DimChunkKey, ProtoChunk> retainedProtos = new ConcurrentHashMap<>();
    /** Small terrain cache for non-target 3x3 neighbours; target chunks use retainedProtos. */
    private final Map<DimChunkKey, ProtoChunk> neighbourCache = new ConcurrentHashMap<>();
    private final Queue<DimChunkKey> neighbourCacheOrder = new ConcurrentLinkedQueue<>();
    private volatile int maxInFlightWindow = -1;
    private static final ThreadLocal<Boolean> IS_DECORATING = ThreadLocal.withInitial(() -> Boolean.FALSE);
    private final AtomicBoolean dirtyPublishSweep = new AtomicBoolean(false);
    private final java.util.concurrent.ConcurrentHashMap<WorldServer, AtomicBoolean> dirtyPublishByWorld =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** Wall-clock deadline until which external producers must not submit new chunks. */
    private final AtomicLong quiescingUntilMs = new AtomicLong(0L);

    /** Separate window held for the whole saveAll call; drain windows must not clear it. */
    private final AtomicLong saveWindowUntilMs = new AtomicLong(0L);
    private final Object quiesceSignal = new Object();

    public final AtomicLong totalGenerationsRequested = new AtomicLong(0);
    private final long pipelineStartTimeMs = System.currentTimeMillis();
    private final AtomicLong windowStartTimeMs = new AtomicLong(0);
    private final AtomicLong windowStartGen = new AtomicLong(0);
    private final AtomicLong totalBaseGenNanos = new AtomicLong(0);
    private final AtomicLong totalBaseGenCount = new AtomicLong(0);
    private final AtomicLong totalFeaturesNanos = new AtomicLong(0);
    private final AtomicLong totalFeaturesCount = new AtomicLong(0);
    public final AtomicLong totalChunksPipeline = new AtomicLong(0);
    public final AtomicLong totalChunksInline = new AtomicLong(0);

    private final AtomicLong lastMetricsLog = new AtomicLong(System.currentTimeMillis());
    private final AtomicLong parallelCount = new AtomicLong(0);
    private final AtomicLong serializedCount = new AtomicLong(0);

    public final AtomicLong guardsBlockedCount = new AtomicLong(0);
    private final ConcurrentHashMap<String, AtomicLong> serializedGeneratorCounts = new ConcurrentHashMap<>();

    // Deadlock Watchdog tracking
    private final AtomicLong watchdogLastPublished = new AtomicLong(0);
    private final AtomicLong watchdogLastProgressTime = new AtomicLong(System.currentTimeMillis());
    private final AtomicBoolean watchdogTriggered = new AtomicBoolean(false);

    // Convoy-free deferred region-lock queue: contended FEATURES and LIGHT chunks wait here
    // WITHOUT holding partial coordinates in AsyncRegionLock.slots, letting every disjoint
    // chunk run immediately across all cores. Woken immediately on every token release.
    // Entries older than DEFERRED_LOCK_ESCALATE_NANOS place a center-only reservation
    // (zero neighbor partial slots held) so starvation is impossible without domino convoys.
    private static final long DEFERRED_LOCK_ESCALATE_NANOS = 3_000_000_000L;
    private static final class CenterReservation {
        final long orderSeq;
        final boolean isLight;
        CenterReservation(long orderSeq, boolean isLight) {
            this.orderSeq = orderSeq;
            this.isLight = isLight;
        }
    }
    private final ConcurrentHashMap<DimChunkKey, CenterReservation> reservedCenters = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, CompletableFuture<Void>> spawnPlotPrewarmFutures = new ConcurrentHashMap<>();
    private static final class DeferredLockEntry {
        final StatusHolder holder;
        final ProtoChunk[] neighbourhood;
        final long enqueuedAtNanos;
        final boolean isLight;
        final long featureStartNanos;
        DeferredLockEntry(StatusHolder holder, ProtoChunk[] neighbourhood, long enqueuedAtNanos) {
            this(holder, neighbourhood, enqueuedAtNanos, false, 0L);
        }
        DeferredLockEntry(StatusHolder holder, ProtoChunk[] neighbourhood, long enqueuedAtNanos,
                          boolean isLight, long featureStartNanos) {
            this.holder = holder;
            this.neighbourhood = neighbourhood;
            this.enqueuedAtNanos = enqueuedAtNanos;
            this.isLight = isLight;
            this.featureStartNanos = featureStartNanos;
        }
    }
    private final ConcurrentHashMap<Integer, DeferredDimQueue> deferredByDim = new ConcurrentHashMap<>();
    private static final class DeferredDimQueue {
        final ConcurrentLinkedQueue<DeferredLockEntry> queue = new ConcurrentLinkedQueue<>();
        final java.util.concurrent.atomic.AtomicInteger count = new java.util.concurrent.atomic.AtomicInteger(0);
        final AtomicBoolean draining = new AtomicBoolean(false);
        final AtomicBoolean drainAgain = new AtomicBoolean(false);
    }
    private final ThreadLocal<ArrayList<DeferredLockEntry>> deferredScratch =
            ThreadLocal.withInitial(() -> new ArrayList<>(32));
    /** Tracks only holders parked at FEATURES_DONE waiting for their 3x3 light barrier. */
    private final java.util.Set<StatusHolder> parkedFeaturesDoneSet = ConcurrentHashMap.newKeySet();
    /** Tracks only holders whose own decoration completed and still await publish. */
    private final java.util.Set<StatusHolder> publishableSet = ConcurrentHashMap.newKeySet();

    private DeferredDimQueue deferredQueue(int dim) {
        return this.deferredByDim.computeIfAbsent(dim, d -> new DeferredDimQueue());
    }

    private void enqueueDeferredLock(int dim, DeferredLockEntry entry) {
        DeferredDimQueue q = deferredQueue(dim);
        q.queue.add(entry);
        q.count.incrementAndGet();
    }

    private boolean hasConflictingReservation(int dim, int cx, int cz, int radius, long myOrder, boolean myIsLight) {
        if (this.reservedCenters.isEmpty()) {
            return false;
        }
        int scan = radius * 2;
        for (int dx = -scan; dx <= scan; dx++) {
            for (int dz = -scan; dz <= scan; dz++) {
                CenterReservation res = this.reservedCenters.get(DimChunkKey.of(dim, cx + dx, cz + dz));
                if (res != null && res.orderSeq < myOrder) {
                    if (myIsLight && res.isLight && (Math.abs(dx) > radius || Math.abs(dz) > radius)) {
                        continue;
                    }
                    return true;
                }
            }
        }
        return false;
    }

    private void clearCenterReservation(StatusHolder holder) {
        if (holder != null && !this.reservedCenters.isEmpty()) {
            this.reservedCenters.remove(holder.getDimChunkKey());
        }
    }

    public static GenerationScheduler getInstance() {
        return INSTANCE;
    }

    public long getGuardsBlockedCount() {
        return this.guardsBlockedCount.get();
    }


    private final java.util.Set<String> warnedSerializedGenerators = ConcurrentHashMap.newKeySet();

    public void recordSerializedGenerator(String className) {
        if (className != null) {
            this.serializedGeneratorCounts.computeIfAbsent(className, k -> new AtomicLong(0)).incrementAndGet();
            if (this.warnedSerializedGenerators.add(className)) {
                WorldFlow.LOGGER.warn("[WorldFlow] Generator '{}' is not marked PARALLEL_SAFE and fell back to WorldFlow-Serial-0. Audit and add a shim or mark PARALLEL_SAFE in CompatRegistry to parallelize it.", className);
            }
        }
    }

    private static int getRegionLockRadius() {
        if (ModConfig.CONCURRENCY == null) return 1;
        return Math.max(1, Math.min(2, ModConfig.CONCURRENCY.lightLockRadius));
    }

    private final java.util.concurrent.ConcurrentHashMap<String, java.lang.reflect.Method> metricsMethodCache =
            new java.util.concurrent.ConcurrentHashMap<>();

    private String safeStaticMetrics(String className, String methodName) {
        String key = className + "#" + methodName;
        java.lang.reflect.Method m = this.metricsMethodCache.get(key);
        if (m == null) {
            try {
                Class<?> c = Class.forName(className, false, GenerationScheduler.class.getClassLoader());
                m = c.getMethod(methodName);
                this.metricsMethodCache.put(key, m);
            } catch (Throwable ignored) {
                return "n/a";
            }
        }
        try {
            Object res = m.invoke(null);
            return res != null ? res.toString() : "n/a";
        } catch (Throwable ignored) {
            return "n/a";
        }
    }

    public Map<String, Long> getSerializedGeneratorCountsSnapshot() {
        Map<String, Long> map = new HashMap<>();
        for (Map.Entry<String, AtomicLong> entry : this.serializedGeneratorCounts.entrySet()) {
            map.put(entry.getKey(), entry.getValue().get());
        }
        return map;
    }

    public void registerPendingWriters(StatusHolder holder) {
        // No-op in pure-predicate publish architecture: publish readiness is evaluated on demand via canPublish()
    }

    /**
     * A chunk is publishable as soon as its own decoration completed.
     *
     * <p>The previous implementation required all 8 neighbours to be decorated too. With the
     * in-flight cap this is a deadlock: decorated chunks cannot publish, so the cap fills with
     * them and the neighbours they wait for can never be admitted. Late neighbour writes are
     * safe because ThreadLocalWorldView.setBlockState synchronises on the published chunk and
     * marks it dirty, so the write is persisted.</p>
     */
    /**
     * A chunk is publishable as soon as its own light stage completed.
     * In the strict FEATURES_DONE -> (3x3 barrier) -> LIGHT -> FULL pipeline,
     * every interior chunk has already waited for all 3x3 FULL neighbors to finish
     * FEATURES before lighting and packet encoding run, so no timer deferral is needed.
     */
    private static volatile java.lang.reflect.Field SERVER_TASK_QUEUE_FIELD;
    private static volatile boolean SERVER_TASK_QUEUE_RESOLVED;

    public boolean canPublish(StatusHolder holder) {
        return holder != null && holder.isOwnDecorationDone();
    }

    @SuppressWarnings("unchecked")
    private static void drainServerScheduledTasks(WorldServer world) {
        if (world == null || world.getMinecraftServer() == null) {
            return;
        }
        net.minecraft.server.MinecraftServer server = world.getMinecraftServer();
        java.lang.reflect.Field f = SERVER_TASK_QUEUE_FIELD;
        if (!SERVER_TASK_QUEUE_RESOLVED) {
            synchronized (GenerationScheduler.class) {
                if (!SERVER_TASK_QUEUE_RESOLVED) {
                    try {
                        f = net.minecraft.server.MinecraftServer.class.getDeclaredField("futureTaskQueue");
                    } catch (NoSuchFieldException e) {
                        try {
                            f = net.minecraft.server.MinecraftServer.class.getDeclaredField("field_175589_i");
                        } catch (NoSuchFieldException ignored) {
                            f = null;
                        }
                    }
                    if (f != null) {
                        f.setAccessible(true);
                    }
                    SERVER_TASK_QUEUE_FIELD = f;
                    SERVER_TASK_QUEUE_RESOLVED = true;
                } else {
                    f = SERVER_TASK_QUEUE_FIELD;
                }
            }
        }
        if (f == null) {
            return;
        }
        try {
            java.util.Queue<java.util.concurrent.FutureTask<?>> queue =
                    (java.util.Queue<java.util.concurrent.FutureTask<?>>) f.get(server);
            if (queue == null || queue.isEmpty()) {
                return;
            }
            while (true) {
                java.util.concurrent.FutureTask<?> task;
                synchronized (queue) {
                    task = queue.poll();
                }
                if (task == null) {
                    break;
                }
                try {
                    task.run();
                } catch (Throwable t) {
                    WorldFlow.LOGGER.warn("[WorldFlow] Error running queued main-thread task during quiesce", t);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    public List<ChunkPos> getOwedBy(StatusHolder holder) {
        if (holder == null) {
            return java.util.Collections.emptyList();
        }
        List<ChunkPos> owed = new ArrayList<>();
        int dim = holder.getDimension();
        int cx = holder.getPos().x;
        int cz = holder.getPos().z;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) continue;
                DimChunkKey nKey = DimChunkKey.of(dim, cx + dx, cz + dz);
                StatusHolder nHolder = this.inFlight.get(nKey);
                if (nHolder != null) {
                    if (nHolder.getTargetStatus() == ChunkStatus.FULL && !nHolder.isOwnDecorationDone() && !nHolder.isDone()) {
                        owed.add(nHolder.getPos());
                    }
                    continue;
                }
                StatusHolder pending = this.pendingRequests.get(nKey);
                if (pending != null && pending.getTargetStatus() == ChunkStatus.FULL && !pending.isOwnDecorationDone() && !pending.isDone()) {
                    owed.add(pending.getPos());
                }
            }
        }
        return owed;
    }

    public int getPendingWritersCount(StatusHolder holder) {
        return getOwedBy(holder).size();
    }

    public void completeWriter(StatusHolder holder) {
        if (holder == null) return;
        if (holder.isDone()) return;
        if (holder.isAbandoned()) {
            removeInFlight(holder.getDimChunkKey(), holder);
            return;
        }
        markFeatureInactive(holder);
        trackFeaturesDoneRemoved(holder);
        boolean firstCompletion = !holder.isOwnDecorationDone();
        if (firstCompletion) {
            cancelPlanIfUnplanned(holder);
        }
        holder.setOwnDecorationDone(true);
        this.publishableSet.add(holder);
        if (firstCompletion) {
            notifyPhaseDependents(holder);
        }
        WorldServer holderWorld = holder.getWorld();
        if (canPublish(holder)) {
            if (holderWorld != null && holderWorld.isCallingFromMinecraftThread()) {
                PublishManager.INSTANCE.publishChunk(holderWorld, holder);
            } else if (holder.markPublishEnqueued()) {
                PublishManager.INSTANCE.enqueueReady(holder);
            }
        } else {
            // Re-arm per-world publish sweep so deferred chunks ALWAYS publish once the
            // 250ms active-neighbor window expires or the neighbor finishes.
            markPublishDirty(holderWorld);
        }
        notifyNeighboursOfCompletion(holderWorld, holder.getPos().x, holder.getPos().z);
        drainDeferredRegionLocks();
    }

    public void markPublishDirty() {
        this.dirtyPublishSweep.set(true);
        for (AtomicBoolean flag : this.dirtyPublishByWorld.values()) {
            flag.set(true);
        }
    }

    public void markPublishDirty(WorldServer world) {
        this.dirtyPublishSweep.set(true);
        if (world != null) {
            this.dirtyPublishByWorld.computeIfAbsent(world, w -> new AtomicBoolean(false)).set(true);
        }
    }

    public void sweepPublishableIfDirty() {
        if (this.dirtyPublishSweep.compareAndSet(true, false)) {
            sweepPublishable(null);
        }
    }

    public void sweepPublishableIfDirty(WorldServer world) {
        if (world == null) {
            sweepPublishableIfDirty();
            return;
        }
        AtomicBoolean flag = this.dirtyPublishByWorld.get(world);
        if (flag != null && flag.compareAndSet(true, false)) {
            sweepPublishable(world);
        } else if (this.dirtyPublishSweep.compareAndSet(true, false)) {
            sweepPublishable(world);
        }
    }

    public void drainDeferredRegionLocks() {
        if (this.deferredByDim.isEmpty()) {
            return;
        }
        for (DeferredDimQueue q : this.deferredByDim.values()) {
            if (q.count.get() > 0 || !q.queue.isEmpty()) {
                drainDeferredRegionLocks(q);
            }
        }
    }

    public void drainDeferredRegionLocks(int dim) {
        DeferredDimQueue q = this.deferredByDim.get(dim);
        if (q != null && (q.count.get() > 0 || !q.queue.isEmpty())) {
            drainDeferredRegionLocks(q);
        }
    }

    private void drainDeferredRegionLocks(DeferredDimQueue q) {
        if (q.count.get() <= 0 && q.queue.isEmpty()) {
            return;
        }
        ArrayList<DeferredLockEntry> batch = this.deferredScratch.get();
        while (true) {
            if (!q.draining.compareAndSet(false, true)) {
                q.drainAgain.set(true);
                if (q.draining.get()) {
                    return;
                }
                continue;
            }
            try {
                do {
                q.drainAgain.set(false);
                int budget = q.count.get();
                if (budget <= 0) {
                    if (q.queue.isEmpty()) {
                        break;
                    }
                    // Self-heal if counter ever drifted below actual queue contents.
                    budget = 1024;
                }
                long now = System.nanoTime();
                int radius = getRegionLockRadius();
                batch.clear();
                for (int i = 0; i < budget; i++) {
                    DeferredLockEntry entry = q.queue.poll();
                    if (entry == null) {
                        break;
                    }
                    if (q.count.get() > 0) {
                        q.count.decrementAndGet();
                    }
                    batch.add(entry);
                }
                if (batch.size() > 1) {
                    // Priority-first drain: LIGHT passes first to free parked FEATURES_DONE memory,
                    // then highest priorityScore (radial burst / closest / forward-cone), then oldest.
                    batch.sort((a, b) -> {
                        if (a.isLight != b.isLight) return a.isLight ? -1 : 1;
                        int ap = a.holder != null ? a.holder.getPriorityScore() : Integer.MIN_VALUE;
                        int bp = b.holder != null ? b.holder.getPriorityScore() : Integer.MIN_VALUE;
                        int c = Integer.compare(bp, ap);
                        if (c != 0) return c;
                        return Long.compare(a.enqueuedAtNanos, b.enqueuedAtNanos);
                    });
                }
                for (int i = 0; i < batch.size(); i++) {
                    DeferredLockEntry entry = batch.get(i);
                    StatusHolder h = entry.holder;
                    if (h == null || h.isDone() || h.isAbandoned() || this.inFlight.get(h.getDimChunkKey()) != h) {
                        if (h != null) {
                            clearCenterReservation(h);
                            h.setDeferredRegionLock(false);
                        }
                        continue;
                    }
                    int dim = h.getDimension();
                    int cx = h.getPos().x;
                    int cz = h.getPos().z;
                    boolean blockedByReservation = hasConflictingReservation(
                            dim, cx, cz, radius, h.getOrderSeq(), entry.isLight);
                    if (entry.isLight) {
                        AsyncRegionLock.LockToken token = blockedByReservation
                                ? null
                                : AsyncRegionLock.INSTANCE.tryAcquireLightImmediate(dim, cx, cz, radius);
                        if (token != null) {
                            clearCenterReservation(h);
                            h.setDeferredRegionLock(false);
                            h.setRegionLockToken(token);
                            if (h.isDone() || h.isAbandoned() || this.inFlight.get(h.getDimChunkKey()) != h) {
                                h.releaseRegionLockToken();
                                continue;
                            }
                            long grantedAt = System.nanoTime();
                            com.cleanroommc.worldflow.pipeline.lighting.AlfheimThreadLocalLight.recordLightLockWait(
                                    grantedAt - entry.enqueuedAtNanos);
                            try {
                                StageExecutors.INSTANCE.executeLight(h, h.getPriorityScore() + PRIORITY_CONTINUATION_BOOST,
                                        () -> executeLightStage(h, h.getWorld(), h.getPos(), h.getProtoChunk(),
                                                entry.neighbourhood, entry.featureStartNanos, grantedAt));
                            } catch (Throwable submitErr) {
                                h.releaseRegionLockToken();
                                throw submitErr;
                            }
                        } else {
                            if (now - entry.enqueuedAtNanos >= DEFERRED_LOCK_ESCALATE_NANOS) {
                                // Center-only reservation: zero neighbor partial slots held -> no domino convoy.
                                this.reservedCenters.putIfAbsent(h.getDimChunkKey(),
                                        new CenterReservation(h.getOrderSeq(), true));
                            }
                            q.queue.add(entry);
                            q.count.incrementAndGet();
                        }
                        continue;
                    }
                    AsyncRegionLock.LockToken token = blockedByReservation
                            ? null
                            : AsyncRegionLock.forDim(dim).tryAcquireImmediate(cx, cz, radius);
                    if (token != null) {
                        clearCenterReservation(h);
                        h.setDeferredRegionLock(false);
                        h.setRegionLockToken(token);
                        if (h.isDone() || h.isAbandoned() || this.inFlight.get(h.getDimChunkKey()) != h) {
                            h.releaseRegionLockToken();
                            continue;
                        }
                        try {
                            StageExecutors.INSTANCE.executeFeature(h.getPriorityScore() + PRIORITY_CONTINUATION_BOOST,
                                    () -> executeFeatures(h, entry.neighbourhood));
                        } catch (Throwable submitErr) {
                            h.releaseRegionLockToken();
                            throw submitErr;
                        }
                    } else {
                        if (now - entry.enqueuedAtNanos >= DEFERRED_LOCK_ESCALATE_NANOS) {
                            // Center-only reservation: zero neighbor partial slots held -> no domino convoy.
                            this.reservedCenters.putIfAbsent(h.getDimChunkKey(),
                                    new CenterReservation(h.getOrderSeq(), false));
                        }
                        q.queue.add(entry);
                        q.count.incrementAndGet();
                    }
                }
            } while (q.drainAgain.get());
            } finally {
                batch.clear();
                q.draining.set(false);
            }
            // Close lost-wakeup race: another thread may have set drainAgain just before draining=false.
            if (!(q.drainAgain.get() && (q.count.get() > 0 || !q.queue.isEmpty()))) {
                return;
            }
        }
    }

    public void sweepPublishable() {
        sweepPublishable(null);
    }

    public void sweepPublishable(WorldServer onlyWorld) {
        if (onlyWorld != null) {
            drainDeferredRegionLocks(DimChunkKey.dimOf(onlyWorld));
        } else {
            drainDeferredRegionLocks();
        }
        if (this.publishableSet.isEmpty()) {
            return;
        }
        boolean stillDeferred = false;
        long now = System.nanoTime();
        for (StatusHolder holder : this.publishableSet) {
            if (holder == null || holder.isDone() || holder.isAbandoned()) {
                this.publishableSet.remove(holder);
                continue;
            }
            if (!holder.isOwnDecorationDone()) {
                continue;
            }
            WorldServer world = holder.getWorld();
            if (onlyWorld != null && world != onlyWorld) {
                if (world != null) {
                    this.dirtyPublishByWorld.computeIfAbsent(world, w -> new AtomicBoolean(false)).set(true);
                }
                continue;
            }
            if (canPublish(holder)) {
                if (world != null && world.isCallingFromMinecraftThread()) {
                    PublishManager.INSTANCE.publishChunk(world, holder);
                } else if (holder.markPublishEnqueued()) {
                    PublishManager.INSTANCE.enqueueReady(holder);
                } else {
                    long enqAt = holder.getPublishEnqueuedAtNanos();
                    long refNanos = enqAt > 0L ? enqAt : holder.getOwnDecorationDoneNanos();
                    long ageMs = refNanos > 0L ? (now - refNanos) / 1_000_000L : Long.MAX_VALUE;
                    if (ageMs > 2000L && !PublishManager.INSTANCE.isPending(holder)) {
                        PublishManager.INSTANCE.enqueueReady(holder);
                    } else if (ageMs <= 2000L && !PublishManager.INSTANCE.isPending(holder)) {
                        stillDeferred = true;
                    }
                }
            } else {
                stillDeferred = true;
            }
        }
        if (stillDeferred) {
            if (onlyWorld != null) {
                this.dirtyPublishByWorld.computeIfAbsent(onlyWorld, w -> new AtomicBoolean(false)).set(true);
            } else {
                this.dirtyPublishSweep.set(true);
            }
        }
    }

    public void requeueOrphaned(StatusHolder holder) {
        if (holder == null || holder.isDone() || holder.isOwnDecorationDone()) {
            return;
        }
        WorldFlow.LOGGER.info(String.format(
                "[WorldFlow] Requeueing orphaned chunk [%d, %d] (stage=%s, worker=%s) for decoration",
                holder.getPos().x, holder.getPos().z, holder.getCurrentStatus(), holder.getLastWorkerName()
        ));
        if (holder.getCurrentStatus() == ChunkStatus.EMPTY) {
            // Must claim the scheduled flag, otherwise the pump sees EMPTY with the flag
            // clear and queues a second base-gen for the same chunk.
            if (holder.markBaseGenScheduled()) {
                GenerationWorkerPool.getInstance().executeBaseGen(holder, () -> executeBaseGeneration(holder));
            }
            return;
        }
        // Always route through checkAndScheduleFeatures so AsyncRegionLock(r=1) is acquired!
        holder.cancelRegionLockRequest();
        holder.resetFeaturesScheduled();
        checkAndScheduleFeatures(holder);
    }

    public void notifyNeighboursOfCompletion(int cx, int cz) {
        notifyNeighboursOfCompletion(null, cx, cz);
    }

    public void notifyNeighboursOfCompletion(WorldServer originWorld, int cx, int cz) {
        boolean anyDeferred = false;
        long now = System.nanoTime();
        if (originWorld == null) {
            return;
        }
        int originDim = DimChunkKey.dimOf(originWorld);
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) continue;
                DimChunkKey nKey = DimChunkKey.of(originDim, cx + dx, cz + dz);
                StatusHolder nHolder = this.inFlight.get(nKey);
                if (nHolder != null && !nHolder.isDone()
                        && nHolder.getCurrentStatus() == ChunkStatus.CARVERS
                        && !nHolder.isFeaturesScheduled() && !nHolder.isWorkerDone()) {
                    checkAndScheduleFeatures(nHolder);
                }
                if (nHolder != null && nHolder.isOwnDecorationDone() && !nHolder.isDone()) {
                    WorldServer world = nHolder.getWorld();
                    if (canPublish(nHolder)) {
                        if (world != null && world.isCallingFromMinecraftThread()) {
                            PublishManager.INSTANCE.publishChunk(world, nHolder);
                        } else if (nHolder.markPublishEnqueued()) {
                            PublishManager.INSTANCE.enqueueReady(nHolder);
                        } else {
                            long enqAt = nHolder.getPublishEnqueuedAtNanos();
                            long refNanos = enqAt > 0L ? enqAt : nHolder.getOwnDecorationDoneNanos();
                            long ageMs = refNanos > 0L ? (now - refNanos) / 1_000_000L : Long.MAX_VALUE;
                            if (ageMs > 2000L && !PublishManager.INSTANCE.isPending(nHolder)) {
                                PublishManager.INSTANCE.enqueueReady(nHolder);
                            }
                        }
                    } else {
                        anyDeferred = true;
                        markPublishDirty(world);
                    }
                }
            }
        }
        if (anyDeferred) {
            markPublishDirty(originWorld);
        } else if (originWorld != null) {
            markPublishDirty(originWorld);
        } else {
            markPublishDirty();
        }
    }

    public void notifyNeighboursOfCarverReadiness(WorldServer world, int cx, int cz) {
        int dim = DimChunkKey.dimOf(world);
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) continue;
                DimChunkKey nKey = DimChunkKey.of(dim, cx + dx, cz + dz);
                StatusHolder nHolder = this.inFlight.get(nKey);
                if (nHolder != null && nHolder.getCurrentStatus() == ChunkStatus.CARVERS
                        && nHolder.getTargetStatus() != ChunkStatus.CARVERS
                        && nHolder.isCarversDone() && !nHolder.isWorkerDone() && !nHolder.isDone()) {
                    checkAndTriggerFeaturesIfReady(nHolder);
                }
            }
        }
    }

    private void checkAndTriggerFeaturesIfReady(StatusHolder holder) {
        if (holder == null || holder.isDone() || holder.isWorkerDone()
                || holder.getTargetStatus() == ChunkStatus.CARVERS) {
            return;
        }
        checkAndScheduleFeatures(holder);
    }

    private final java.util.concurrent.atomic.AtomicBoolean watchdogScheduled =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    private GenerationScheduler() {
        // Feed the pool autoscaler with the real pipeline depth (queue alone is misleading).
        GenerationWorkerPool.getInstance().setInFlightSupplier(() -> this.inFlight.size());
        ensureWatchdog();
    }

    /**
     * (Re)starts the watchdog on the current worker pool. Called on client startup and on
     * every world start, because singleplayer shuts the pool down when leaving a world.
     */
    public void ensureWatchdog() {
        if (this.watchdogScheduled.compareAndSet(false, true)) {
            try {
                GenerationWorkerPool.getInstance().scheduleWithFixedDelay(this::runWatchdogCheck, 5, 5, TimeUnit.SECONDS);
            } catch (Throwable t) {
                this.watchdogScheduled.set(false);
                WorldFlow.LOGGER.warn("[WorldFlow] Failed to start the generation watchdog", t);
            }
        }
    }

    /**
     * Drops every runtime reference after the world (or integrated server) shuts down, so
     * a singleplayer world reload starts clean and no ProtoChunk/world object is pinned.
     */
    public void resetRuntimeState() {
        this.watchdogScheduled.set(false);
        this.inFlight.clear();
        this.carverInFlightCount.set(0);
        this.fullTargetInFlightCount.set(0);
        this.featuresDoneInFlightCount.set(0);
        this.requestOrderSequence.set(0);
        this.fullPlanSequence.set(0);
        this.fullFeatureOrderSequence.set(0);
        this.planHoldersByOrder.clear();
        this.activeWriters.clear();
        this.deferredByDim.clear();
        this.parkedFeaturesDoneSet.clear();
        this.publishableSet.clear();
        SpawnBurstCoordinator.INSTANCE.reset();
        this.reservedCenters.clear();
        this.spawnPlotPrewarmFutures.clear();
        this.dirtyPublishSweep.set(false);
        this.dirtyPublishByWorld.clear();
        AsyncRegionLock.INSTANCE.clearAllDimensions();
        com.cleanroommc.worldflow.pipeline.otg.BO4PlanLookahead.clearWorldCaches();
        this.pendingRequestQueue.clear();
        this.lastRescorePlayerChunk.clear();
        this.pendingCarverQueue.clear();
        this.pendingRequests.clear();
        this.batchTargets.clear();
        this.completedPhaseTargets.clear();
        this.protectedRefCounts.clear();
        this.retainedProtos.clear();
        this.neighbourCache.clear();
        this.neighbourCacheOrder.clear();
        this.serializedGeneratorCounts.clear();
        this.batchStencilRefs.clear();
        PublishManager.INSTANCE.reset();
        SerializedLanePool.INSTANCE.clear();
        com.cleanroommc.worldflow.cascade.staging.CascadeBlockBuffer.INSTANCE.clear();
        com.cleanroommc.worldflow.pipeline.structure.StructureNbtStager.clear();
        com.cleanroommc.worldflow.pipeline.otg.OTGStructureService.resetPlotted();
        com.cleanroommc.worldflow.pipeline.otg.OTGParallelContext.clearWorldCaches();
        com.cleanroommc.worldflow.pipeline.otg.OTGCompatBridge.clearWorldCaches();
        com.cleanroommc.worldflow.pipeline.otg.OtgCacheRegistry.clearAll();
        clearLostCitiesCaches();
        com.cleanroommc.worldflow.pipeline.isolation.PublishedChunkMirror.clearAll();
        com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView.clearAllPendingLightDeltas();
        com.cleanroommc.worldflow.pipeline.lighting.AlfheimThreadLocalLight.clearAll();
        com.cleanroommc.worldflow.pipeline.isolation.WorkerGeneratorContext.clearAll();
    }

    private void retainProtected(StatusHolder holder) {
        if (holder == null) return;
        ConcurrentHashMap<Long, java.util.concurrent.atomic.AtomicInteger> map =
                this.protectedRefCounts.computeIfAbsent(holder.getDimension(), d -> new ConcurrentHashMap<>());
        int cx = holder.getPos().x;
        int cz = holder.getPos().z;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                long k = ChunkPos.asLong(cx + dx, cz + dz);
                map.computeIfAbsent(k, x -> new java.util.concurrent.atomic.AtomicInteger())
                        .incrementAndGet();
            }
        }
    }

    private void releaseProtected(StatusHolder holder) {
        if (holder == null) return;
        ConcurrentHashMap<Long, java.util.concurrent.atomic.AtomicInteger> map =
                this.protectedRefCounts.get(holder.getDimension());
        if (map == null) return;
        int cx = holder.getPos().x;
        int cz = holder.getPos().z;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                long k = ChunkPos.asLong(cx + dx, cz + dz);
                map.computeIfPresent(k, (x, count) ->
                        count.decrementAndGet() <= 0 ? null : count);
            }
        }
    }

    private static int computePlayerPriorityScore(WorldServer world, int cx, int cz, GenerationPriority priority) {
        int base = (priority != null ? priority : GenerationPriority.BACKGROUND).getWeight() * 10000;
        if (priority != GenerationPriority.PLAYER || world == null) {
            return base;
        }
        int dim = DimChunkKey.dimOf(world);
        int burstScore = SpawnBurstCoordinator.INSTANCE.priorityScoreFor(dim, cx, cz);
        if (burstScore != Integer.MIN_VALUE) {
            return burstScore;
        }
        if (world.playerEntities.isEmpty()) {
            return base;
        }
        int bestDistSq = Integer.MAX_VALUE;
        boolean inForwardCone = false;
        for (int i = 0; i < world.playerEntities.size(); i++) {
            net.minecraft.entity.player.EntityPlayer p = world.playerEntities.get(i);
            if (p == null) continue;
            int px = ((int) Math.floor(p.posX)) >> 4;
            int pz = ((int) Math.floor(p.posZ)) >> 4;
            int dx = cx - px;
            int dz = cz - pz;
            int d2 = dx * dx + dz * dz;
            if (d2 < bestDistSq) bestDistSq = d2;
            double vx = p.motionX;
            double vz = p.motionZ;
            if (vx * vx + vz * vz >= 0.01d && ((cx - p.posX / 16.0d) * vx + (cz - p.posZ / 16.0d) * vz) > 0.0d) {
                inForwardCone = true;
            }
        }
        int distPenalty = bestDistSq == Integer.MAX_VALUE ? 0 : Math.min(12000, bestDistSq * 6);
        return base - distPenalty + (inForwardCone ? 3000 : 0);
    }

    public void forceRefreshPendingPriorities(int dim) {
        this.lastRescorePlayerChunk.remove(dim);
        rescoreAllPending();
    }

    private void refreshPendingPrioritiesIfNeeded() {
        if (this.pendingRequestQueue.isEmpty()) {
            return;
        }
        net.minecraft.server.MinecraftServer server =
                net.minecraftforge.fml.common.FMLCommonHandler.instance().getMinecraftServerInstance();
        if (server == null || server.worlds == null) {
            return;
        }
        boolean moved = false;
        for (WorldServer w : server.worlds) {
            if (w == null || w.playerEntities == null || w.playerEntities.isEmpty()) {
                continue;
            }
            int dim = DimChunkKey.dimOf(w);
            SpawnBurstCoordinator.INSTANCE.checkTimeout(dim);
            net.minecraft.entity.player.EntityPlayer p = w.playerEntities.get(0);
            if (p == null) continue;
            int px = ((int) Math.floor(p.posX)) >> 4;
            int pz = ((int) Math.floor(p.posZ)) >> 4;
            int thresh = SpawnBurstCoordinator.INSTANCE.isBurstActive(dim) ? 1 : 2;
            Long prev = this.lastRescorePlayerChunk.get(dim);
            if (prev == null) {
                this.lastRescorePlayerChunk.put(dim, ChunkPos.asLong(px, pz));
                moved = true;
            } else {
                int opx = (int) prev.longValue();
                int opz = (int) (prev.longValue() >> 32);
                if (Math.abs(px - opx) >= thresh || Math.abs(pz - opz) >= thresh) {
                    this.lastRescorePlayerChunk.put(dim, ChunkPos.asLong(px, pz));
                    moved = true;
                }
            }
        }
        if (!moved) {
            return;
        }
        rescoreAllPending();
    }

    private void rescoreAllPending() {
        java.util.ArrayList<StatusHolder> drained = new java.util.ArrayList<>(this.pendingRequestQueue.size());
        this.pendingRequestQueue.drainTo(drained);
        for (int i = 0; i < drained.size(); i++) {
            StatusHolder h = drained.get(i);
            if (h == null || h.isDone() || h.isAbandoned()) {
                if (h != null) h.clearFullQueueQueued();
                continue;
            }
            if (h.getInitialPriority() == GenerationPriority.PLAYER) {
                h.setPriorityScore(computePlayerPriorityScore(h.getWorld(), h.getPos().x, h.getPos().z, GenerationPriority.PLAYER));
            }
            this.pendingRequestQueue.add(h);
        }
        if (!this.deferredByDim.isEmpty()) {
            for (DeferredDimQueue dq : this.deferredByDim.values()) {
                if (dq.count.get() <= 0) continue;
                for (DeferredLockEntry entry : dq.queue) {
                    StatusHolder h = entry != null ? entry.holder : null;
                    if (h != null && !h.isDone() && !h.isAbandoned()
                            && h.getInitialPriority() == GenerationPriority.PLAYER) {
                        h.setPriorityScore(computePlayerPriorityScore(h.getWorld(), h.getPos().x, h.getPos().z, GenerationPriority.PLAYER));
                    }
                }
            }
        }
    }

    private StatusHolder createHolder(WorldServer world, int x, int z, ChunkStatus targetStatus, GenerationPriority priority) {
        StatusHolder holder = new StatusHolder(world, x, z, targetStatus, priority);
        holder.setPriorityScore(computePlayerPriorityScore(world, x, z, priority));
        holder.setOrderSeq(this.requestOrderSequence.incrementAndGet());
        if (targetStatus == ChunkStatus.FULL) {
            holder.setFullOrder(this.fullFeatureOrderSequence.incrementAndGet());
            if (com.cleanroommc.worldflow.pipeline.otg.BO4PlanLookahead.shouldPlan(world)) {
                holder.setPlanOrder(this.fullPlanSequence.incrementAndGet());
            }
        }
        com.cleanroommc.worldflow.debug.WorldFlowTrace.log("HOLDER_CREATE", "dim", world != null ? world.provider.getDimension() : -999,
                "x", x, "z", z, "target", targetStatus, "priority", priority,
                "orderSeq", holder.getOrderSeq(), "fullOrder", holder.getFullOrder(), "planOrder", holder.getPlanOrder(),
                "inFlight", this.inFlight.size(), "fullInFlight", this.fullTargetInFlightCount.get(),
                "carverInFlight", this.carverInFlightCount.get(), "maxWindow", getMaxInFlightWindow());
        return holder;
    }

    private void publishPlanOrder(StatusHolder holder) {
        if (holder != null && holder.getPlanOrder() > 0L) {
            this.planHoldersByOrder.put(holder.getPlanOrder(), holder);
        }
    }

    private void assignPlanOrder(StatusHolder holder) {
        if (holder == null || holder.getTargetStatus() != ChunkStatus.FULL) {
            return;
        }
        if (holder.getFullOrder() <= 0L) {
            holder.setFullOrder(this.fullFeatureOrderSequence.incrementAndGet());
        }
        if (holder.getPlanOrder() > 0L) {
            return;
        }
        if (!com.cleanroommc.worldflow.pipeline.otg.BO4PlanLookahead.shouldPlan(holder.getWorld())) {
            return;
        }
        long order = this.fullPlanSequence.incrementAndGet();
        holder.setPlanOrder(order);
        this.planHoldersByOrder.put(order, holder);
    }

    private void cancelPlanIfUnplanned(StatusHolder holder) {
        if (holder == null || holder.isPlanDone() || holder.getPlanOrder() <= 0L) {
            return;
        }
        this.planHoldersByOrder.remove(holder.getPlanOrder(), holder);
        com.cleanroommc.worldflow.pipeline.otg.BO4PlanLookahead.cancelPlan(holder);
    }

    public void markFeatureActive(StatusHolder holder) {
        markFeatureActive(holder, false);
    }

    public void markFeatureActive(StatusHolder holder, boolean isLight) {
        if (holder != null && holder.getOrderSeq() > 0L) {
            long order = holder.getOrderSeq();
            if (WorldFlowAssertions.enabled()) {
                int myDim = holder.getDimension();
                int r = getRegionLockRadius();
                int exclusiveMinDist = r * 2;
                AsyncRegionLock.LockToken myTok = holder.getRegionLockToken();
                for (Map.Entry<Long, ActiveWriter> e : this.activeWriters.entrySet()) {
                    if (e.getKey() == order) continue;
                    ActiveWriter otherEntry = e.getValue();
                    if (otherEntry == null || otherEntry.holder == null || otherEntry.holder == holder) continue;
                    StatusHolder other = otherEntry.holder;
                    if (other.getDimension() != myDim) continue;
                    int dx = Math.abs(other.getPos().x - holder.getPos().x);
                    int dz = Math.abs(other.getPos().z - holder.getPos().z);
                    boolean otherLight = otherEntry.isLight;
                    if (isLight && otherLight) {
                        // Asymmetric RW light lock: exclusive WRITE on center, shared READ on radius r.
                        // Two LIGHT passes conflict only if one's center lies inside the other's READ halo.
                        WorldFlowAssertions.check(dx > r || dz > r,
                                "O-DAG1 overlapping active light writers [" + holder.getPos() + " order=" + order
                                        + " tok=" + describeToken(myTok)
                                        + "] vs [" + other.getPos() + " order=" + e.getKey()
                                        + " tok=" + describeToken(other.getRegionLockToken()) + "] r=" + r);
                    } else {
                        // Exclusive FEATURES lock (r-radius WRITE) conflicts with any other r-radius WRITE or READ.
                        WorldFlowAssertions.check(dx > exclusiveMinDist || dz > exclusiveMinDist,
                                "O-DAG1 overlapping active feature writers [" + holder.getPos() + " order=" + order
                                        + " light=" + isLight + " tok=" + describeToken(myTok)
                                        + "] vs [" + other.getPos() + " order=" + e.getKey()
                                        + " light=" + otherLight + " tok=" + describeToken(other.getRegionLockToken()) + "] r=" + r);
                    }
                }
            }
            this.activeWriters.put(order, new ActiveWriter(holder, isLight));
        }
    }

    private static String describeToken(AsyncRegionLock.LockToken tok) {
        if (tok == null) return "null";
        return "(" + tok.centerX + "," + tok.centerZ + ",r=" + tok.radius + ",rel=" + tok.isReleased() + ")";
    }

    public void markFeatureInactive(StatusHolder holder) {
        if (holder != null) {
            if (holder.getOrderSeq() > 0L) {
                long order = holder.getOrderSeq();
                this.activeWriters.computeIfPresent(order, (k, w) -> w.holder == holder ? null : w);
            }
            clearCenterReservation(holder);
            holder.releaseRegionLockToken();
            drainDeferredRegionLocks(holder.getDimension());
        }
    }

    public static boolean isFeatureWriterActive(long orderSeq) {
        return orderSeq > 0L && INSTANCE.activeWriters.containsKey(orderSeq);
    }

    public long minActiveFeatureOrder() {
        long min = Long.MAX_VALUE;
        for (Long o : this.activeWriters.keySet()) {
            if (o != null && o < min) min = o;
        }
        return min;
    }

    /** Minimum active feature order excluding the given holder order (used for its own prefix flush). */
    public long minActiveFeatureOrderExcluding(long excludedOrder) {
        long min = Long.MAX_VALUE;
        for (Long o : this.activeWriters.keySet()) {
            if (o != null && o != excludedOrder && o < min) min = o;
        }
        return min;
    }

    /** True when a feature/lighting writer is currently active for exactly this chunk. */
    public boolean isChunkFeatureWriterActive(int cx, int cz) {
        for (ActiveWriter w : this.activeWriters.values()) {
            if (w != null && w.holder != null && w.holder.getPos().x == cx && w.holder.getPos().z == cz) {
                return true;
            }
        }
        return false;
    }

    public boolean hasActiveFeatureWriters() {
        return !this.activeWriters.isEmpty();
    }

    private void trackInFlightAdded(StatusHolder holder) {
        if (holder == null) return;
        boolean carver = holder.getTargetStatus() == ChunkStatus.CARVERS;
        int cat = holder.trackInFlight(carver);
        if (cat == 1) {
            this.carverInFlightCount.incrementAndGet();
        } else if (cat == 2) {
            this.fullTargetInFlightCount.incrementAndGet();
        }
        if (WorldFlowAssertions.enabled()) {
            WorldFlowAssertions.checkCount(this.carverInFlightCount.get(), "carverInFlightCount");
            WorldFlowAssertions.checkCount(this.fullTargetInFlightCount.get(), "fullTargetInFlightCount");
        }
        // Reconcile if a target upgrade raced the insertion.
        if (cat == 1 && holder.getTargetStatus() != ChunkStatus.CARVERS) {
            if (holder.tryUpgradeTrackedToFull()) {
                this.carverInFlightCount.decrementAndGet();
                this.fullTargetInFlightCount.incrementAndGet();
            }
        }
    }

    private void trackInFlightUpgradedToFull(StatusHolder holder) {
        if (holder != null && holder.tryUpgradeTrackedToFull()) {
            this.carverInFlightCount.decrementAndGet();
            this.fullTargetInFlightCount.incrementAndGet();
        }
    }

    private void trackFeaturesDoneAdded(StatusHolder holder) {
        if (holder != null && holder.markFeaturesDoneCounted()) {
            this.parkedFeaturesDoneSet.add(holder);
            com.cleanroommc.worldflow.pipeline.otg.MemoryBudget.setParkedFeaturesDone(
                    this.featuresDoneInFlightCount.incrementAndGet());
        }
    }

    private void trackFeaturesDoneRemoved(StatusHolder holder) {
        if (holder != null && holder.unmarkFeaturesDoneCounted()) {
            this.parkedFeaturesDoneSet.remove(holder);
            com.cleanroommc.worldflow.pipeline.otg.MemoryBudget.setParkedFeaturesDone(
                    this.featuresDoneInFlightCount.decrementAndGet());
        }
    }

    private int lightBarrierReserve() {
        return Math.max(64, GenerationWorkerPool.getMaxTotalWorkers() * 8);
    }

    private int lightHaloAdmissionLimit() {
        return getMaxInFlightWindow() + lightBarrierReserve();
    }

    private int activeFullInFlightCount() {
        return Math.max(0, this.fullTargetInFlightCount.get() - this.featuresDoneInFlightCount.get());
    }

    private static int minProgressFloor() {
        return Math.max(4, GenerationWorkerPool.getMaxTotalWorkers());
    }

    private static void clearLostCitiesCaches() {
        String[] classes = {
                "mcjty.lostcities.dimensions.world.lost.BuildingInfo",
                "mcjty.lostcities.dimensions.world.lost.BiomeInfo",
                "mcjty.lostcities.dimensions.world.lost.CitySphere",
                "mcjty.lostcities.dimensions.world.lost.Highway",
                "mcjty.lostcities.dimensions.world.lost.Railway",
                "mcjty.lostcities.dimensions.world.lost.City",
                "mcjty.lostcities.dimensions.world.WorldTypeTools"
        };
        for (String cn : classes) {
            try {
                Class<?> c = Class.forName(cn, false, GenerationScheduler.class.getClassLoader());
                c.getMethod("cleanCache").invoke(null);
            } catch (Throwable ignored) {
            }
        }
    }

    private void trackInFlightRemoved(StatusHolder holder) {
        if (holder == null) return;
        trackFeaturesDoneRemoved(holder);
        int cat = holder.untrackInFlight();
        if (cat == 1) {
            this.carverInFlightCount.decrementAndGet();
        } else if (cat == 2) {
            this.fullTargetInFlightCount.decrementAndGet();
        }
        if (WorldFlowAssertions.enabled()) {
            WorldFlowAssertions.checkCount(this.carverInFlightCount.get(), "carverInFlightCount");
            WorldFlowAssertions.checkCount(this.fullTargetInFlightCount.get(), "fullTargetInFlightCount");
        }
    }

    private void enqueuePendingFull(StatusHolder holder) {
        if (holder != null && holder.markFullQueueQueued()) {
            this.pendingRequestQueue.add(holder);
        }
    }

    private boolean promotePending(DimChunkKey key, StatusHolder pending) {
        StatusHolder prev = this.inFlight.putIfAbsent(key, pending);
        if (prev == null) {
            trackInFlightAdded(pending);
            retainProtected(pending);
            this.pendingRequests.remove(key, pending);
            // Compute request-order dependency edges once the holder is visible in inFlight,
            // so completion notifications cannot race the initialization.
            this.initFeatureDependencies(pending);
            registerPendingWriters(pending);
            com.cleanroommc.worldflow.debug.WorldFlowTrace.log("PROMOTE", "x", pending.getPos().x, "z", pending.getPos().z,
                    "orderSeq", pending.getOrderSeq(), "fullOrder", pending.getFullOrder(),
                    "planOrder", pending.getPlanOrder(), "target", pending.getTargetStatus(),
                    "inFlight", this.inFlight.size(), "fullInFlight", this.fullTargetInFlightCount.get(),
                    "carverInFlight", this.carverInFlightCount.get());
            advanceChunk(pending);
            return true;
        }
        if (prev != pending) {
            this.pendingRequests.remove(key, pending);
            chainFutures(prev, pending);
        }
        return false;
    }

    public CompletableFuture<Chunk> requestChunk(WorldServer world, int x, int z, GenerationPriority priority) {
        return requestChunk(world, x, z, ChunkStatus.FULL, priority);
    }

    /**
     * True only for the actual generation pools. The old {@code startsWith("WorldFlow-")}
     * also matched "WorldFlow-Benchmark" and "WorldFlow-Structures", which made external
     * producers bypass the in-flight cap, the save quiesce, and the off-thread disk guard.
     */
    private static boolean isGenerationWorkerThread() {
        String name = Thread.currentThread().getName();
        return name.startsWith("WorldFlow-Worker-") || name.startsWith("WorldFlow-BaseGen-")
                || name.startsWith("WorldFlow-Features-") || name.startsWith("WorldFlow-GenLever-");
    }

    private static Chunk worldflow$loadedChunk(WorldServer world, int x, int z) {
        if (world == null) {
            return null;
        }
        if (world.isCallingFromMinecraftThread()) {
            return world.getChunkProvider().getLoadedChunk(x, z);
        }
        return com.cleanroommc.worldflow.pipeline.isolation.PublishedChunkMirror.get(world, x, z);
    }

    /** External producers wait out a save; workers and the server thread never do. */
    private void awaitQuiesce(WorldServer world) {
        if (isGenerationWorkerThread()) {
            return;
        }
        if (world != null && world.getMinecraftServer() != null
                && world.getMinecraftServer().isCallingFromMinecraftThread()) {
            return;
        }
        long cap = System.currentTimeMillis() + 120_000L;
        synchronized (this.quiesceSignal) {
            while (true) {
                long now = System.currentTimeMillis();
                long until = Math.max(this.quiescingUntilMs.get(), this.saveWindowUntilMs.get());
                if (now >= until || now >= cap) {
                    return;
                }
                long waitMs = Math.min(until, cap) - now;
                if (waitMs <= 0) return;
                try {
                    this.quiesceSignal.wait(Math.min(waitMs, 1000L));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private static String modKey(String className) {
        int d1 = className.indexOf('.');
        if (d1 < 0) return className;
        int d2 = className.indexOf('.', d1 + 1);
        if (d2 < 0) return className;
        int d3 = className.indexOf('.', d2 + 1);
        return d3 < 0 ? className : className.substring(0, d3);
    }

    public boolean isQuiescing() {
        return System.currentTimeMillis() < this.quiescingUntilMs.get();
    }

    public boolean isSaveWindowActive() {
        return System.currentTimeMillis() < this.saveWindowUntilMs.get();
    }

    public void beginSaveWindow(long maxBlockMs) {
        this.saveWindowUntilMs.accumulateAndGet(System.currentTimeMillis() + Math.max(1000L, maxBlockMs), Math::max);
    }

    public void endSaveWindow() {
        this.saveWindowUntilMs.set(0L);
        synchronized (this.quiesceSignal) { this.quiesceSignal.notifyAll(); }
    }

    public void beginQuiesce(long maxBlockMs) {
        long until = System.currentTimeMillis() + Math.max(1000L, maxBlockMs);
        this.quiescingUntilMs.accumulateAndGet(until, Math::max);
    }

    public void endQuiesce() {
        this.quiescingUntilMs.set(0L);
        synchronized (this.quiesceSignal) { this.quiesceSignal.notifyAll(); }
    }

    public CompletableFuture<Chunk> requestChunk(WorldServer world, int x, int z, ChunkStatus targetStatus, GenerationPriority priority) {
        awaitQuiesce(world);
        com.cleanroommc.worldflow.pipeline.otg.OTGParallelContext.warmTreeResources(world);
        int dim = DimChunkKey.dimOf(world);
        DimChunkKey key = DimChunkKey.of(dim, x, z);
        totalGenerationsRequested.incrementAndGet();

        // Initialize burst window if idle
        if (this.inFlight.isEmpty() && this.pendingRequests.isEmpty()) {
            long now = System.currentTimeMillis();
            long totalGen = PublishManager.INSTANCE.totalChunksPublished.get() + this.totalChunksInline.get();
            this.windowStartTimeMs.set(now);
            this.windowStartGen.set(totalGen);
        }

        // 1. Is chunk already in memory?
        Chunk loaded = worldflow$loadedChunk(world, x, z);
        if (loaded != null) {
            return CompletableFuture.completedFuture(loaded);
        }

        // 3. Already tracked in pipeline?
        StatusHolder existing = this.inFlight.get(key);
        if (existing != null) {
            existing.bumpPriority(priority);
            boolean retryNew = false;
            if (targetStatus == ChunkStatus.FULL) {
                synchronized (existing) {
                    if (existing.isCarverOnlyFinished()) {
                        // Base gen already handed this holder off as a CARVERS-only neighbour.
                        // Its future is a terrain-only chunk; a FULL request needs a new holder.
                        retryNew = true;
                    } else if (existing.getTargetStatus() != ChunkStatus.FULL) {
                        existing.setTargetStatus(ChunkStatus.FULL);
                        assignPlanOrder(existing);
                        trackInFlightUpgradedToFull(existing);
                        registerPendingWriters(existing);
                        if (existing.getCurrentStatus().isAtLeast(ChunkStatus.CARVERS) && !existing.isDone()) {
                            advanceChunk(existing);
                        }
                    }
                }
            }
            if (!retryNew) {
                return existing.getFuture();
            }
            if (this.inFlight.remove(key, existing)) {
                trackInFlightRemoved(existing);
                cancelPlanIfUnplanned(existing);
                notifyPhaseDependents(existing);
                releaseProtected(existing);
            }
        }

        StatusHolder pending = this.pendingRequests.get(key);
        if (pending != null) {
            pending.bumpPriority(priority);
            boolean becomesFull = targetStatus == ChunkStatus.FULL
                    && pending.getTargetStatus() != ChunkStatus.FULL;
            pending.setTargetStatus(targetStatus);
            if (becomesFull) {
                // A pending CARVERS halo holder upgraded to FULL joins the phase-ordered FULL
                // queue; its stale carver-queue entry is skipped when polled (no O(n) remove).
                assignPlanOrder(pending);
                trackInFlightUpgradedToFull(pending);
                enqueuePendingFull(pending);
            }
            if (priority == GenerationPriority.IMMEDIATE) {
                drainPendingRequests();
            }
            return pending.getFuture();
        }

        com.cleanroommc.worldflow.debug.WorldFlowTrace.log("REQ", "dim", world != null ? world.provider.getDimension() : -999,
                "x", x, "z", z, "target", targetStatus, "priority", priority, "inFlight", this.inFlight.size(),
                "pending", this.pendingRequests.size());
        boolean isServerThread = world.getMinecraftServer() != null && world.getMinecraftServer().isCallingFromMinecraftThread();
        boolean isWorkerThread = isGenerationWorkerThread();

        // 2. DISK-EXISTENCE GUARD: Check if chunk is saved on disk — NEVER overwrite existing world data!
        if (world.getChunkProvider().chunkLoader != null && world.getChunkProvider().chunkLoader.isChunkGeneratedAt(x, z)) {
            if (isServerThread) {
                Chunk diskChunk = world.getChunkProvider().loadChunk(x, z);
                if (diskChunk != null) {
                            return CompletableFuture.completedFuture(diskChunk);
                }
            } else {
                // ChunkProviderServer.loadChunk mutates loadedChunks/loadingChunks and runs
                // onLoad/populate/entity hooks. Never call it from a worker or external
                // thread: schedule the complete vanilla load on the server thread.
                CompletableFuture<Chunk> loadedFuture = new CompletableFuture<>();
                try {
                    world.addScheduledTask(() -> {
                        try {
                            Chunk diskChunk = world.getChunkProvider().loadChunk(x, z);
                            if (diskChunk == null) {
                                diskChunk = worldflow$loadedChunk(world, x, z);
                            }
                            if (diskChunk != null) {
                                                }
                            loadedFuture.complete(diskChunk);
                        } catch (Throwable t) {
                            loadedFuture.completeExceptionally(t);
                        }
                    });
                } catch (Throwable t) {
                    loadedFuture.completeExceptionally(t);
                }
                return loadedFuture;
            }
        }

        // 5. Carver cache check: Re-use cached base terrain and jump directly to CARVERS!
        ProtoChunk cachedCarvers = this.retainedProtos.get(key);
        if (cachedCarvers == null) cachedCarvers = this.neighbourCache.get(key);
        if (cachedCarvers != null && cachedCarvers.getWorld() != world) {
            cachedCarvers = null;
        }
        if (cachedCarvers != null && cachedCarvers.getChunk() instanceof com.cleanroommc.worldflow.pipeline.IWorldFlowChunk
                && ((com.cleanroommc.worldflow.pipeline.IWorldFlowChunk) cachedCarvers.getChunk()).worldflow$isPublished()) {
            Chunk live = worldflow$loadedChunk(world, x, z);
            if (live != null) {
                return CompletableFuture.completedFuture(live);
            }
            this.retainedProtos.remove(key, cachedCarvers);
            this.neighbourCache.remove(key, cachedCarvers);
            cachedCarvers = null;
        }
        if (cachedCarvers != null && targetStatus == ChunkStatus.FULL) {
            int cachedMaxInFlight = getMaxInFlightWindow();
            boolean cachedPressure = activeFullInFlightCount() >= minProgressFloor()
                    && com.cleanroommc.worldflow.pipeline.otg.MemoryBudget.softBackpressure();
            if (activeFullInFlightCount() < cachedMaxInFlight
                    && this.fullTargetInFlightCount.get() < lightHaloAdmissionLimit()
                    && !cachedPressure) {
                StatusHolder holder = createHolder(world, x, z, ChunkStatus.FULL, priority);
                holder.getProtoChunk().setUnderlyingChunk(cachedCarvers.getChunk());
                holder.setCurrentStatus(ChunkStatus.CARVERS);
                holder.getCarversFuture().complete(cachedCarvers.getChunk());

                StatusHolder prev = this.inFlight.putIfAbsent(key, holder);
                if (prev != null) {
                    cancelPlanIfUnplanned(holder);
                    prev.bumpPriority(priority);
                    if (targetStatus == ChunkStatus.FULL && prev.getTargetStatus() != ChunkStatus.FULL) {
                        prev.setTargetStatus(targetStatus);
                        assignPlanOrder(prev);
                        trackInFlightUpgradedToFull(prev);
                    }
                    return prev.getFuture();
                }
                publishPlanOrder(holder);
                trackInFlightAdded(holder);
                initFeatureDependencies(holder);
                retainProtected(holder);
                registerPendingWriters(holder);
                advanceChunk(holder);
                return holder.getFuture();
            }
            // In-flight full: fall through to normal bounded pending admission.
        }

        // 6. In-flight backpressure / memory guard: Cap maximum concurrent in-flight generations.
        // Never stall an idle/under-utilized pool below minProgressFloor() under ZGC pressure.
        int maxInFlight = getMaxInFlightWindow();
        boolean memoryPressure = activeFullInFlightCount() >= minProgressFloor()
                && com.cleanroommc.worldflow.pipeline.otg.MemoryBudget.softBackpressure();
        if (activeFullInFlightCount() >= maxInFlight
                || this.fullTargetInFlightCount.get() >= lightHaloAdmissionLimit()
                || memoryPressure) {
            // Queue admission without blocking/sleeping; drainPendingRequests promotes when
            // in-flight drops / memory pressure clears. No worker/server bypass.
            StatusHolder holder = createHolder(world, x, z, targetStatus, priority);
            if (cachedCarvers != null && cachedCarvers.getChunk() != null) {
                holder.getProtoChunk().setUnderlyingChunk(cachedCarvers.getChunk());
                holder.setCurrentStatus(ChunkStatus.CARVERS);
                holder.getCarversFuture().complete(cachedCarvers.getChunk());
            }
            StatusHolder prevPending = this.pendingRequests.putIfAbsent(key, holder);
            if (prevPending != null) {
                cancelPlanIfUnplanned(holder);
                prevPending.bumpPriority(priority);
                boolean becomesFull = targetStatus == ChunkStatus.FULL
                        && prevPending.getTargetStatus() != ChunkStatus.FULL;
                prevPending.setTargetStatus(targetStatus);
                if (becomesFull) {
                    assignPlanOrder(prevPending);
                    trackInFlightUpgradedToFull(prevPending);
                    enqueuePendingFull(prevPending);
                }
                return prevPending.getFuture();
            }
            publishPlanOrder(holder);
            if (targetStatus == ChunkStatus.CARVERS) {
                this.pendingCarverQueue.add(holder);
            } else {
                enqueuePendingFull(holder);
            }
            return holder.getFuture();
        }

        // 7. Register new StatusHolder in inFlight
        StatusHolder holder = createHolder(world, x, z, targetStatus, priority);
        StatusHolder prev = this.inFlight.putIfAbsent(key, holder);
        if (prev != null) {
            cancelPlanIfUnplanned(holder);
            prev.bumpPriority(priority);
            if (targetStatus == ChunkStatus.FULL && prev.getTargetStatus() != ChunkStatus.FULL) {
                prev.setTargetStatus(targetStatus);
                assignPlanOrder(prev);
                trackInFlightUpgradedToFull(prev);
            }
            return prev.getFuture();
        }
        publishPlanOrder(holder);
        trackInFlightAdded(holder);
        initFeatureDependencies(holder);
        retainProtected(holder);
        registerPendingWriters(holder);

        // 8. Begin staged pipeline execution
        advanceChunk(holder);
        return holder.getFuture();
    }

    public CompletableFuture<Chunk> requestCarversChunk(WorldServer world, int x, int z) {
        com.cleanroommc.worldflow.debug.WorldFlowTrace.log("CARVER_REQ", "dim", world != null ? world.provider.getDimension() : -999,
                "x", x, "z", z);
        awaitQuiesce(world);
        int dim = DimChunkKey.dimOf(world);
        DimChunkKey key = DimChunkKey.of(dim, x, z);

        // 1. Is it loaded in live world?
        Chunk loaded = worldflow$loadedChunk(world, x, z);
        if (loaded != null) {
            return CompletableFuture.completedFuture(loaded);
        }

        // 1b. Disk-existence guard: never regenerate an existing saved chunk for halo reads.
        if (world.getChunkProvider().chunkLoader != null
                && world.getChunkProvider().chunkLoader.isChunkGeneratedAt(x, z)) {
            if (world.getMinecraftServer() != null
                    && world.getMinecraftServer().isCallingFromMinecraftThread()) {
                Chunk disk = world.getChunkProvider().loadChunk(x, z);
                if (disk != null) {
                            return CompletableFuture.completedFuture(disk);
                }
            } else {
                CompletableFuture<Chunk> diskFuture = new CompletableFuture<>();
                try {
                    world.addScheduledTask(() -> {
                        try {
                            Chunk disk = world.getChunkProvider().loadChunk(x, z);
                            if (disk == null) disk = worldflow$loadedChunk(world, x, z);
                            if (disk != null) {
                                                }
                            diskFuture.complete(disk);
                        } catch (Throwable t) {
                            diskFuture.completeExceptionally(t);
                        }
                    });
                } catch (Throwable t) {
                    diskFuture.completeExceptionally(t);
                }
                return diskFuture;
            }
        }

        // 2. Is it retained terrain?
        ProtoChunk cached = this.retainedProtos.get(key);
        if (cached == null) cached = this.neighbourCache.get(key);
        if (cached != null && cached.getWorld() != world) {
            cached = null;
        }
        if (cached != null) {
            Chunk cachedChunk = cached.getChunk();
            if (cachedChunk instanceof com.cleanroommc.worldflow.pipeline.IWorldFlowChunk
                    && ((com.cleanroommc.worldflow.pipeline.IWorldFlowChunk) cachedChunk).worldflow$isPublished()) {
                Chunk live = worldflow$loadedChunk(world, x, z);
                if (live != null) {
                    return CompletableFuture.completedFuture(live);
                }
                this.retainedProtos.remove(key, cached);
                this.neighbourCache.remove(key, cached);
            } else {
                return CompletableFuture.completedFuture(cachedChunk);
            }
        }

        // 3. Is it already in flight?
        StatusHolder existing = this.inFlight.get(key);
        if (existing != null) {
            existing.bumpPriority(GenerationPriority.PLAYER);
            return existing.getCarversFuture();
        }

        // 4. Was it queued in pendingRequests? Drain within its own bounded halo admission.
        StatusHolder pending = this.pendingRequests.get(key);
        if (pending != null) {
            pending.bumpPriority(GenerationPriority.PLAYER);
            drainPendingRequests();
            // Break inFlight <-> pendingRequests deadlocks (both under full FULL window
            // and during save quiesce): eagerly carve pure-compute base terrain for a
            // pending neighbour needed by an already-inFlight chunk. executeBaseGeneration
            // will NOT schedule FEATURES while the holder remains outside inFlight.
            if (pending.isCarversDone() && pending.getProtoChunk() != null
                    && pending.getProtoChunk().getChunk() != null) {
                // Pending FULL holder was already carved (e.g. from neighbourCache before it
                // was evicted). Re-publish its retained terrain so waiters never deadlock.
                putNeighbourCache(key, pending.getProtoChunk());
                return CompletableFuture.completedFuture(pending.getProtoChunk().getChunk());
            }
            if (!pending.isCarversDone() && !pending.isBaseGenRunning() && !pending.isDone()
                    && !pending.isAbandoned() && this.inFlight.get(key) != pending
                    && pending.markBaseGenScheduled()) {
                GenerationWorkerPool.getInstance().executeBaseGen(pending, () -> executeBaseGeneration(pending));
            }
            return pending.getCarversFuture();
        }

        // 5. Bound neighbour terrain requests too. They are dependencies, but a feature
        // worker can request eight of them per target; without a ceiling the dependency
        // wavefront grows without bound. Keep a separate carver queue so dependencies can
        // always drain even when the FULL target window is full.
        int haloLimit = com.cleanroommc.worldflow.pipeline.otg.MemoryBudget.carverHaloCap(
                GenerationWorkerPool.getMaxTotalWorkers());
        if (this.carverInFlightCount.get() >= haloLimit) {
            StatusHolder holder = createHolder(world, x, z, ChunkStatus.CARVERS, GenerationPriority.PLAYER);
            StatusHolder prevPending = this.pendingRequests.putIfAbsent(key, holder);
            if (prevPending != null) {
                prevPending.bumpPriority(GenerationPriority.PLAYER);
                return prevPending.getCarversFuture();
            }
            this.pendingCarverQueue.add(holder);
            return holder.getCarversFuture();
        }
        // 6. Create new StatusHolder with targetStatus = CARVERS
        StatusHolder holder = createHolder(world, x, z, ChunkStatus.CARVERS, GenerationPriority.PLAYER);
        StatusHolder prev = this.inFlight.putIfAbsent(key, holder);
        if (prev != null) {
            prev.bumpPriority(GenerationPriority.PLAYER);
            return prev.getCarversFuture();
        }
        trackInFlightAdded(holder);
        retainProtected(holder);

        advanceChunk(holder);
        return holder.getCarversFuture();
    }

    /**
     * Self-healing advance: drives a holder forward when a scheduling hand-off was lost.
     * Safe to call from the server thread, the watchdog, or a bench thread: duplicate work is
     * prevented by the scheduled/running flags and a 1s grace period.
     */
    public void pump(StatusHolder holder) {
        if (holder == null || holder.isDone()) {
            return;
        }
        long now = System.nanoTime();
        ChunkStatus stage = holder.getCurrentStatus();
        if (stage == ChunkStatus.EMPTY) {
            if (!holder.isCarversDone() && !holder.isBaseGenRunning()) {
                long ageMs = holder.getBaseGenScheduledAtNanos() > 0L
                        ? (now - holder.getBaseGenScheduledAtNanos()) / 1_000_000L : Long.MAX_VALUE;
                if (!holder.isBaseGenScheduled() || ageMs > 30_000L) {
                    holder.resetBaseGenScheduled();
                    advanceChunk(holder);
                }
            }
        } else if (stage == ChunkStatus.CARVERS) {
            if (holder.getTargetStatus() == ChunkStatus.CARVERS) {
                if (holder.isCarversDone() && !holder.isDone()) {
                    holder.getFuture().complete(holder.getProtoChunk().getChunk());
                    removeInFlight(holder.getDimChunkKey());
                }
                return;
            }
            if (holder.isCarversDone() && !holder.isWorkerDone() && !holder.isSerialPending()) {
                long ageMs = holder.getFeaturesScheduledAtNanos() > 0L
                        ? (now - holder.getFeaturesScheduledAtNanos()) / 1_000_000L : Long.MAX_VALUE;
                // A "running" flag older than 60s means the task died without clearing it.
                if (holder.isFeaturesRunning() && ageMs > 60_000L) {
                    WorldFlow.LOGGER.warn("[WorldFlow] Clearing stale feature-running flag for chunk [{}, {}] (age {}ms)",
                            holder.getPos().x, holder.getPos().z, ageMs);
                    holder.setFeaturesRunning(false);
                    holder.resetFeaturesScheduled();
                }
                // If legitimately parked waiting on an AsyncRegionLock token (or deferred retry), do not cancel/double-acquire.
                if (holder.isDeferredRegionLock()) {
                    drainDeferredRegionLocks();
                    return;
                }
                AsyncRegionLock.LockRequest pendingLock = holder.getRegionLockRequest();
                if (pendingLock != null && !pendingLock.isCompleted() && !pendingLock.isCancelled()) {
                    return;
                }
                // If the feature pool is empty, a scheduled feature task was lost or
                // rejected. Requeue immediately. Otherwise keep the 30s guard to avoid
                // duplicating a task that is merely waiting in a busy queue.
                if (!holder.isFeaturesRunning()
                        && (!holder.isFeaturesScheduled() || ageMs > 30_000L)) {
                    holder.cancelRegionLockRequest();
                    holder.resetFeaturesScheduled();
                    checkAndScheduleFeatures(holder);
                }
            }
        } else if (stage == ChunkStatus.FEATURES_DONE) {
            if (!holder.isWorkerDone() && !holder.isLightRunning()) {
                if (holder.isDeferredRegionLock()) {
                    drainDeferredRegionLocks();
                    return;
                }
                AsyncRegionLock.LockRequest pendingLock = holder.getRegionLockRequest();
                if (pendingLock != null && !pendingLock.isCompleted() && !pendingLock.isCancelled()) {
                    return;
                }
                long ageMs = holder.getLightScheduledAtNanos() > 0L
                        ? (now - holder.getLightScheduledAtNanos()) / 1_000_000L : Long.MAX_VALUE;
                if (!holder.isLightScheduled()) {
                    checkAndScheduleLight(holder);
                } else if (ageMs > 30_000L) {
                    holder.cancelRegionLockRequest();
                    holder.resetLightScheduled();
                    checkAndScheduleLight(holder);
                }
            }
        } else if (stage == ChunkStatus.FEATURES || stage == ChunkStatus.LIGHT) {
            if (holder.isWorkerDone() && !holder.isOwnDecorationDone()) {
                completeWriter(holder);
            } else if (holder.isOwnDecorationDone() && !holder.isDone()) {
                WorldServer world = holder.getWorld();
                if (canPublish(holder)) {
                    if (world != null && world.isCallingFromMinecraftThread()) {
                        PublishManager.INSTANCE.publishChunk(world, holder);
                    } else if (holder.markPublishEnqueued() || !PublishManager.INSTANCE.isPending(holder)) {
                        PublishManager.INSTANCE.enqueueReady(holder);
                    }
                } else {
                    markPublishDirty(world);
                }
            }
        }
    }

    public void advanceChunk(StatusHolder holder) {
        if (holder.isDone()) {
            return;
        }

        ChunkStatus current = holder.getCurrentStatus();

        if (current == ChunkStatus.EMPTY) {
            // Stage 0 -> CARVERS: generate base terrain on dedicated BaseGen pool (pure compute, zero dependencies)
            if (holder.markBaseGenScheduled()) {
                GenerationWorkerPool.getInstance().executeBaseGen(holder, () -> executeBaseGeneration(holder));
            }
        } else if (current == ChunkStatus.CARVERS) {
            if (holder.getTargetStatus() == ChunkStatus.CARVERS) {
                // Neighbour-only request: it exists to supply terrain to a decorating chunk.
                // Decorating it would cascade to its own 8 neighbours (queue explosion).
                if (holder.isCarversDone() && !holder.isDone()) {
                    holder.getFuture().complete(holder.getProtoChunk().getChunk());
                    removeInFlight(holder.getDimChunkKey());
                }
                return;
            }
            // Stage CARVERS -> FEATURES: decorate with a best-effort 3x3 neighbourhood
            checkAndScheduleFeatures(holder);
        } else if (current == ChunkStatus.FEATURES_DONE) {
            checkAndScheduleLight(holder);
        } else if (current == ChunkStatus.FEATURES || current == ChunkStatus.LIGHT) {
            // Hand off to completeWriter to publish only when no pending writers remain
            completeWriter(holder);
        }
    }

    private void executeBaseGeneration(StatusHolder holder) {
        executeBaseGeneration(holder, true);
    }

    private void executeBaseGeneration(StatusHolder holder, boolean retryOnMainThread) {
        WorldServer world = holder.getWorld();
        ChunkPos pos = holder.getPos();
        ProtoChunk proto = holder.getProtoChunk();
        holder.setLastWorkerName(Thread.currentThread().getName());

        if (holder.isAbandoned()) {
            return;
        }
        long startNanos = System.nanoTime();
        holder.setBaseGenRunning(true);
        proto.setOwnerThread(Thread.currentThread());
        ThreadLocalWorldView.enter(world, pos, proto, "BaseGen", holder.getOrderSeq());
        com.cleanroommc.worldflow.debug.WorldFlowTrace.log("BASE_START", "dim", world.provider.getDimension(),
                "x", pos.x, "z", pos.z, "orderSeq", holder.getOrderSeq(), "fullOrder", holder.getFullOrder(),
                "target", holder.getTargetStatus(), "retry", !retryOnMainThread);
        try {
            IChunkGenerator generator = WorkerGeneratorContext.get().getChunkGenerator(world);
            Chunk generatedChunk = generator.generateChunk(pos.x, pos.z);
            com.cleanroommc.worldflow.debug.WorldFlowTrace.log("BASE_END", "dim", world.provider.getDimension(),
                    "x", pos.x, "z", pos.z, "orderSeq", holder.getOrderSeq(), "fullOrder", holder.getFullOrder(),
                    "durationNs", System.nanoTime() - startNanos, "generator", generator.getClass().getName(),
                    "hasChunk", generatedChunk != null);
            if (holder.isAbandoned()) {
                return;
            }
            if (generatedChunk != null) {
                proto.setUnderlyingChunk(generatedChunk);
            }
            if (generator.getClass().getName().startsWith("com.pg85.otg.")) {
                com.pg85.otg.forge.world.ForgeWorld forgeWorld = WorkerGeneratorContext.get().getForgeWorld(world, generator);
                if (forgeWorld != null) {
                    proto.ensureBiomesFilled(forgeWorld);
                }
            }
            holder.setCurrentStatus(ChunkStatus.CARVERS);
            holder.getCarversFuture().complete(proto.getChunk());
        } catch (Throwable t) {
            if (retryOnMainThread) {
                // Never publish a partial, undecorated chunk. Re-run terrain generation on
                // the server thread (where unsafe mod hooks are safe), then continue the
                // normal feature pipeline from the completed carver stage.
                WorldFlow.LOGGER.warn("[WorldFlow] Off-thread error in base terrain generation for chunk [{}, {}], retrying on the main thread", pos.x, pos.z, t);
                retryBaseGenOnMainThread(holder);
                return;
            }
            throw new RuntimeException(t);
        } finally {
            ThreadLocalWorldView.exit();
            this.totalBaseGenNanos.addAndGet(System.nanoTime() - startNanos);
            this.totalBaseGenCount.incrementAndGet();
            this.parallelCount.incrementAndGet();
            holder.setBaseGenRunning(false);
            proto.setOwnerThread(null);
            checkLogMetrics();
        }

        // Retain terrain for the local 3x3 DAG. Target chunks are pinned by exact
        // stencil refcounts after publish; non-target neighbours and eagerly-carved
        // pending holders use the small ring cache.
        if (holder.getTargetStatus() == ChunkStatus.CARVERS
                || this.inFlight.get(holder.getDimChunkKey()) != holder) {
            putNeighbourCache(holder.getDimChunkKey(), proto);
        }
        // Notify neighbours that this chunk has reached CARVERS
        notifyNeighboursOfCarverReadiness(world, pos.x, pos.z);

        // If target was only CARVERS (e.g. neighbour dependency), complete future and remove from inFlight!
        boolean carverOnly;
        synchronized (holder) {
            carverOnly = holder.tryFinishCarverOnly();
            if (carverOnly) {
                holder.getFuture().complete(proto.getChunk());
            }
        }
        if (carverOnly) {
            // Neighbour-only holder: own/worker decoration is not part of its contract.
            removeInFlightQuiet(holder.getDimChunkKey(), holder);
            return;
        }
        if (this.inFlight.get(holder.getDimChunkKey()) != holder) {
            // Eagerly carved while still queued in pendingRequests as a FULL target;
            // wait for promotePending() to admit it before scheduling FEATURES.
            return;
        }

        // Otherwise advance to features stage
        advanceChunk(holder);
    }


    private int dependencyAdmissionLimit() {
        int maxInFlight = getMaxInFlightWindow();
        int workers = GenerationWorkerPool.getMaxTotalWorkers();
        return maxInFlight + Math.max(8, Math.min(256, workers));
    }

    /** Finds older overlapping (5x5 Chebyshev radius 2) active holders for request-order DAG. */
    private long[] findOlderDependencyKeys(StatusHolder holder) {
        if (holder == null || holder.getTargetStatus() != ChunkStatus.FULL) {
            return new long[0];
        }
        long[] deps = new long[24];
        int count = 0;
        int cx = holder.getPos().x;
        int cz = holder.getPos().z;
        int dim = holder.getDimension();
        long myOrder = holder.getOrderSeq();
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                if (dx == 0 && dz == 0) continue;
                long key = ChunkPos.asLong(cx + dx, cz + dz);
                DimChunkKey dKey = DimChunkKey.of(dim, key);
                StatusHolder other = this.inFlight.get(dKey);
                if (other == null) {
                    other = this.pendingRequests.get(dKey);
                }
                if (other == null || other == holder) continue;
                if (other.getOrderSeq() >= myOrder) continue;
                if (other.isAbandoned() || other.isOwnDecorationDone() || other.isDone()) continue;
                deps[count++] = key;
            }
        }
        if (count == 0) return new long[0];
        return java.util.Arrays.copyOf(deps, count);
    }

    private void initFeatureDependencies(StatusHolder holder) {
        // Replaced by non-blocking AsyncRegionLock(r=1) in DETERMINISTIC_PARALLEL mode:
        // zero 5x5 dependency graph, zero exponential recursion, zero HashSet churn.
        if (holder == null) return;
        holder.setFeatureDependencyKeys(new long[0]);
        holder.initPendingPhaseDeps(0);
    }

    private void nudgeDependencyHolder(WorldServer world, StatusHolder dep) {
        if (dep == null || dep.isDone() || dep.isAbandoned()) {
            return;
        }
        ChunkStatus st = dep.getCurrentStatus();
        if (st == ChunkStatus.EMPTY) {
            if (!dep.isBaseGenScheduled() || !dep.isBaseGenRunning()) {
                advanceChunk(dep);
            }
        } else if (st == ChunkStatus.CARVERS && dep.isCarversDone() && !dep.isWorkerDone() && !dep.isSerialPending()) {
            // Never recurse through a phase-dep chain: the dependency graph branches
            // exponentially (~24 deps^depth) and pegs all workers allocating HashSets.
            // Only schedule directly when this dependency's own phase gate is open;
            // otherwise wait for notifyPhaseDependents() from its older deps.
            if (dep.getPendingPhaseDeps() <= 0) {
                checkAndScheduleFeatures(dep);
            }
        }
    }

    private void ensureFeatureDependencies(StatusHolder holder, WorldServer world, int cx, int cz) {
        // No-op: AsyncRegionLock(r=1) enforces stencil mutual exclusion non-blockingly.
    }

    /**
     * Promotes one older request-order dependency even when normal FULL slots are full,
     * within a bounded reserve. Dependency edges strictly decrease orderSeq, so recursion
     * terminates and visited bounds each wakeup.
     */
    private void ensureDependencyPromoted(WorldServer world, DimChunkKey nKey, int depLimit, java.util.HashSet<DimChunkKey> visited) {
        if (world == null) return;
        if (!visited.add(nKey)) return;
        if (this.inFlight.containsKey(nKey)) return;
        StatusHolder dep = this.pendingRequests.get(nKey);
        if (dep == null) return;
        if (dep.getTargetStatus() != ChunkStatus.FULL) {
            // CARVERS halo holders have their own admission budget; no feature dependency to promote.
            return;
        }
        long[] deps = findOlderDependencyKeys(dep);
        for (long d : deps) {
            ensureDependencyPromoted(world, DimChunkKey.of(nKey.dim, d), depLimit, visited);
        }
        if (this.pendingRequests.get(nKey) != dep) return;
        if (this.fullTargetInFlightCount.get() >= depLimit) return;
        this.promotePending(nKey, dep);
    }

    public void notifyFeatureDependents(StatusHolder completed) {
        if (completed == null) return;
        if (!completed.markPhaseDepsNotified()) return;
        int dim = completed.getDimension();
        long completedKey = completed.getChunkKey();
        int cx = completed.getPos().x;
        int cz = completed.getPos().z;
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                if (dx == 0 && dz == 0) continue;
                DimChunkKey nKey = DimChunkKey.of(dim, cx + dx, cz + dz);
                StatusHolder dep = this.inFlight.get(nKey);
                if (dep == null || dep == completed) continue;
                if (!dep.dependsOnKey(completedKey)) continue;
                int remaining;
                synchronized (dep) {
                    if (dep.getPendingPhaseDeps() <= 0) continue;
                    if (!dep.dependsOnKey(completedKey)) continue;
                    dep.clearFeatureDependencyKey(completedKey);
                    remaining = dep.decrementPhaseDeps();
                    WorldFlowAssertions.check(remaining >= 0,
                            "M5 dependency count below zero for [" + dep.getPos() + "]"); 
                }
                if (remaining <= 0) {
                    checkAndScheduleFeatures(dep);
                } else {
                    ensureFeatureDependencies(dep, dep.getWorld(), dep.getPos().x, dep.getPos().z);
                }
            }
        }
    }

    // Backwards-compatible alias for existing call sites.
    public void notifyPhaseDependents(StatusHolder completed) {
        notifyFeatureDependents(completed);
    }

    private void ensureEarlierPlanProgress(StatusHolder holder) {
        long myOrder = holder != null ? holder.getPlanOrder() : 0L;
        if (myOrder <= 1L || this.planHoldersByOrder.isEmpty()) {
            return;
        }
        long oldestOrder = Long.MAX_VALUE;
        StatusHolder oldest = null;
        for (Map.Entry<Long, StatusHolder> e : this.planHoldersByOrder.entrySet()) {
            long order = e.getKey();
            StatusHolder h = e.getValue();
            if (order >= myOrder || order >= oldestOrder || h == null || h == holder
                    || h.isPlanDone() || h.isAbandoned() || h.isDone()) {
                continue;
            }
            oldestOrder = order;
            oldest = h;
        }
        if (oldest == null) {
            return;
        }
        DimChunkKey key = oldest.getDimChunkKey();
        StatusHolder inFlightDep = this.inFlight.get(key);
        if (inFlightDep != null) {
            nudgeDependencyHolder(oldest.getWorld(), inFlightDep);
        } else {
            ensureDependencyPromoted(oldest.getWorld(), key, dependencyAdmissionLimit(),
                    new java.util.HashSet<DimChunkKey>(16));
        }
    }

    public void onPlanReady(StatusHolder holder) {
        if (holder == null || holder.isDone() || holder.isAbandoned()) {
            return;
        }
        if (holder.getPlanOrder() > 0L) {
            this.planHoldersByOrder.remove(holder.getPlanOrder(), holder);
        }
        if (holder.getTargetStatus() == ChunkStatus.CARVERS) {
            return;
        }
        checkAndScheduleFeatures(holder);
    }

    private void checkAndScheduleFeatures(StatusHolder holder) {
        if (holder == null || holder.isDone() || holder.isWorkerDone()
                || holder.isFeaturesScheduled() || holder.isSerialPending()
                || holder.getTargetStatus() == ChunkStatus.CARVERS) {
            return;
        }
        WorldServer world = holder.getWorld();
        int cx = holder.getPos().x;
        int cz = holder.getPos().z;
        // The 3x3 CARVERS barrier below is the correctness boundary; the phase-dep
        // counter only orders the wavefront. Wait briefly for it, then proceed: an
        // earlier-phase halo/target may never publish, and the old unbounded wait
        // stranded the wavefront tail.
        // Strict event-driven phase DAG: earlier-parity neighbours notifyPhaseDependents()
        // wakes this holder when their writer completes. No timeout bypass.
        // While waiting on phase deps, still promote earlier-phase target dependencies
        // (including FULL targets sitting in pendingRequests) so the event can fire.
        if (holder.getPendingPhaseDeps() > 0) {
            ensureFeatureDependencies(holder, world, cx, cz);
            return;
        }
        if (holder.isSerialPending()) {
            return;
        }

        // Pass 1: verify all 8 neighbours are loaded/cached/reached CARVERS without allocating
        // a throwaway neighbourhood map on every failed wake-up.
        boolean allNeighboursReady = true;
        int dim = holder.getDimension();
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) continue;
                int nx = cx + dx;
                int nz = cz + dz;
                long nRawKey = ChunkPos.asLong(nx, nz);
                DimChunkKey nKey = DimChunkKey.of(dim, nRawKey);

                Chunk loaded = worldflow$loadedChunk(world, nx, nz);
                if (loaded != null) {
                    continue;
                }
                ProtoChunk cached = this.retainedProtos.get(nKey);
                if (cached == null) cached = this.neighbourCache.get(nKey);
                if (cached != null && cached.getWorld() == world) {
                    continue;
                }
                StatusHolder nHolder = this.inFlight.get(nKey);
                if (nHolder != null) {
                    if (!nHolder.getCurrentStatus().isAtLeast(ChunkStatus.CARVERS)) {
                        allNeighboursReady = false;
                        if (nHolder.markBaseGenScheduled()) {
                            GenerationWorkerPool.getInstance().executeBaseGen(nHolder, () -> executeBaseGeneration(nHolder));
                        }
                        if (!nHolder.getCarversFuture().isDone() && holder.markFeatureWaitKey(nRawKey)) {
                            nHolder.getCarversFuture().whenComplete((c, t) -> {
                                if (!holder.isDone() && !holder.isFeaturesScheduled() && !holder.isAbandoned()) {
                                    checkAndScheduleFeatures(holder);
                                }
                            });
                        }
                    }
                    continue;
                }
                allNeighboursReady = false;
                CompletableFuture<Chunk> neighbourFuture = requestCarversChunk(world, nx, nz);
                if (neighbourFuture != null) {
                    if (neighbourFuture.isDone()) {
                        // Deduplicate retry per neighbour key to avoid tight-looping when a done future leaves cache empty.
                        if (!holder.isDone() && !holder.isFeaturesScheduled() && !holder.isAbandoned()
                                && holder.markFeatureWaitKey(nRawKey)) {
                            GenerationWorkerPool.getInstance().executeWorker(() -> checkAndScheduleFeatures(holder));
                        }
                    } else if (holder.markFeatureWaitKey(nRawKey)) {
                        neighbourFuture.whenComplete((c, t) -> {
                            if (holder != null && !holder.isDone() && !holder.isFeaturesScheduled() && !holder.isAbandoned()) {
                                checkAndScheduleFeatures(holder);
                            }
                        });
                    }
                }
            }
        }
        if (!allNeighboursReady) {
            return;
        }
        // Pass 2: all neighbours ready; fill the 9-slot stencil directly (no HashMap/Long boxing).
        ProtoChunk[] neighbourhood = new ProtoChunk[9];
        neighbourhood[4] = holder.getProtoChunk();
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) continue;
                int nx = cx + dx;
                int nz = cz + dz;
                DimChunkKey nKey = DimChunkKey.of(dim, nx, nz);
                if (worldflow$loadedChunk(world, nx, nz) != null) {
                    continue;
                }
                ProtoChunk cached = this.retainedProtos.get(nKey);
                if (cached == null) cached = this.neighbourCache.get(nKey);
                if (cached != null && cached.getWorld() == world) {
                    neighbourhood[(dx + 1) * 3 + (dz + 1)] = cached;
                    continue;
                }
                StatusHolder nHolder = this.inFlight.get(nKey);
                if (nHolder != null && nHolder.getCurrentStatus().isAtLeast(ChunkStatus.CARVERS)) {
                    neighbourhood[(dx + 1) * 3 + (dz + 1)] = nHolder.getProtoChunk();
                    continue;
                }
                StatusHolder nPending = this.pendingRequests.get(nKey);
                if (nPending != null && nPending.isCarversDone() && nPending.getProtoChunk() != null
                        && nPending.getProtoChunk().getChunk() != null) {
                    putNeighbourCache(nKey, nPending.getProtoChunk());
                    neighbourhood[(dx + 1) * 3 + (dz + 1)] = nPending.getProtoChunk();
                    continue;
                }
                // A neighbour raced away between passes; its completion callback will wake us.
                return;
            }
        }
        if (com.cleanroommc.worldflow.pipeline.otg.BO4PlanLookahead.shouldPlan(world) && !holder.isPlanDone()) {
            if (holder.markPlanScheduled()) {
                holder.setFeatureNeighbourhood(neighbourhood);
                com.cleanroommc.worldflow.pipeline.otg.BO4PlanLookahead.submit(holder);
            }
            ensureEarlierPlanProgress(holder);
            return;
        }
        if (com.cleanroommc.worldflow.pipeline.otg.OTGCompatBridge.isBo4World(world)
                && !com.cleanroommc.worldflow.pipeline.otg.OTGCompatBridge.isSpawnPlotReady(world)) {
            CompletableFuture<Void> existingPrewarm = this.spawnPlotPrewarmFutures.get(dim);
            if (existingPrewarm == null) {
                CompletableFuture<Void> created = new CompletableFuture<>();
                existingPrewarm = this.spawnPlotPrewarmFutures.putIfAbsent(dim, created);
                if (existingPrewarm == null) {
                    existingPrewarm = created;
                    final WorldServer fWorld = world;
                    final CompletableFuture<Void> fDone = created;
                    GenerationWorkerPool.getInstance().executeWorker(() -> {
                        try {
                            com.cleanroommc.worldflow.pipeline.otg.OTGCompatBridge.ensureSpawnPlotOutsideRegionLock(fWorld);
                        } catch (Throwable t) {
                            WorldFlow.LOGGER.debug("[WorldFlow] OTG spawn plot prewarm failed for dim {}", dim, t);
                        } finally {
                            fDone.complete(null);
                            drainDeferredRegionLocks();
                        }
                    });
                }
            }
            if (!existingPrewarm.isDone()) {
                if (holder.markFeatureWaitKey(Long.MIN_VALUE ^ dim)) {
                    existingPrewarm.whenComplete((v, t) -> {
                        if (!holder.isDone() && !holder.isFeaturesScheduled() && !holder.isAbandoned()) {
                            checkAndScheduleFeatures(holder);
                        }
                    });
                }
                return;
            }
        }
        if (holder.markFeaturesScheduled()) {
            holder.clearFeatureWaitKeys();
            final boolean useRegionLock = ModConfig.CONCURRENCY == null || ModConfig.CONCURRENCY.enableRegionLocking;
            com.cleanroommc.worldflow.debug.WorldFlowTrace.log("FEAT_SCHED", "x", cx, "z", cz,
                    "orderSeq", holder.getOrderSeq(), "fullOrder", holder.getFullOrder(),
                    "regionLock", useRegionLock);
            if (useRegionLock) {
                // Fast convoy-free path: acquire full 3x3 atomically without holding partial coordinates
                // or jumping ahead of an older center-only reservation.
                int radius = getRegionLockRadius();
                boolean blocked = hasConflictingReservation(dim, cx, cz, radius, holder.getOrderSeq(), false);
                AsyncRegionLock.LockToken immediate = blocked
                        ? null
                        : AsyncRegionLock.forDim(dim).tryAcquireImmediate(cx, cz, radius);
                if (immediate != null) {
                    clearCenterReservation(holder);
                    holder.setRegionLockToken(immediate);
                    if (holder.isDone() || holder.isAbandoned() || this.inFlight.get(holder.getDimChunkKey()) != holder) {
                        holder.releaseRegionLockToken();
                        drainDeferredRegionLocks();
                        return;
                    }
                    try {
                        StageExecutors.INSTANCE.executeFeature(holder.getPriorityScore(),
                                () -> executeFeatures(holder, neighbourhood));
                    } catch (Throwable submitErr) {
                        holder.releaseRegionLockToken();
                        drainDeferredRegionLocks();
                        throw submitErr;
                    }
                } else {
                    // Convoy-free deferral: hold ZERO partial coordinates while waiting so
                    // disjoint chunks scale across all cores (event-driven wake on every release;
                    // center-only reservation after DEFERRED_LOCK_ESCALATE_NANOS).
                    holder.setDeferredRegionLock(true);
                    enqueueDeferredLock(dim, new DeferredLockEntry(holder, neighbourhood, System.nanoTime()));
                    // Close lost-wakeup race if a neighbor finished between tryAcquireImmediate and add.
                    drainDeferredRegionLocks(dim);
                }
            } else {
                StageExecutors.INSTANCE.executeFeature(holder.getPriorityScore(),
                        () -> executeFeatures(holder, neighbourhood));
            }
        }
    }

    private void executeFeatures(StatusHolder holder, ProtoChunk[] neighbourhood) {
        if (holder == null || holder.isAbandoned() || holder.isDone()) {
            if (holder != null) {
                holder.releaseRegionLockToken();
            }
            return;
        }
        if (IS_DECORATING.get()) {
            WorldFlow.LOGGER.warn("[WorldFlow] Detected recursive feature execution on thread {} for chunk [{}, {}], resubmitting",
                    Thread.currentThread().getName(), holder.getPos().x, holder.getPos().z);
            GenerationWorkerPool.getInstance().executeFeatures(holder, () -> executeFeatures(holder, neighbourhood));
            return;
        }
        try {
            markFeatureActive(holder, false);
        } catch (Throwable t) {
            // Release token and clear scheduled flag so the holder is never permanently stranded (fixes M9).
            markFeatureInactive(holder);
            holder.resetFeaturesScheduled();
            throw t;
        }
        IS_DECORATING.set(true);
        holder.setFeaturesRunning(true);
        holder.setSerialPending(false);
        holder.setNextGeneratorIndex(0);

        WorldServer world = holder.getWorld();
        ChunkPos pos = holder.getPos();
        ProtoChunk proto = holder.getProtoChunk();
        holder.setLastWorkerName(Thread.currentThread().getName());
        long startNanos = System.nanoTime();
        holder.setFeatureStageStartNanos(startNanos);
        com.cleanroommc.worldflow.debug.WorldFlowTrace.log("FEAT_START", "dim", world.provider.getDimension(),
                "x", pos.x, "z", pos.z, "orderSeq", holder.getOrderSeq(), "fullOrder", holder.getFullOrder(),
                "planOrder", holder.getPlanOrder(), "strict", false,
                "priorityScore", holder.getPriorityScore());

        com.cleanroommc.worldflow.pipeline.isolation.PopulationHighestBlocksCache.reset();
        try {
            // Apply older-order cross-chunk writes before any feature reads own/neighbor state.
            long startLimit = Math.min(holder.getOrderSeq(), this.minActiveFeatureOrder());
            proto.flushStagedBlocksBefore(world, startLimit);
        } catch (Throwable flushErr) {
            WorldFlow.LOGGER.debug("[WorldFlow] Pre-feature staged flush failed for chunk [{}, {}]", pos.x, pos.z, flushErr);
        }
        try {
            ThreadLocalWorldView.enter(world, pos, proto, "Features", holder.getOrderSeq());
            if (ModConfig.CONCURRENCY == null || ModConfig.CONCURRENCY.strictWorldRandStream) {
                // DETERMINISTIC_PARALLEL: stateless coordinate-seeded RNG for world.rand & Math.random() shims.
                com.cleanroommc.worldflow.pipeline.util.ThreadLocalWorldRandom.seedWorldRandForChunk(world, pos.x, pos.z);
                com.cleanroommc.worldflow.pipeline.util.StrictModRandom.seedForChunk(world.getSeed(), pos.x, pos.z);
            }
        } catch (Throwable t) {
            WorldFlow.LOGGER.warn("[WorldFlow] Failed to enter generation context for chunk [{}, {}]", pos.x, pos.z, t);
            markFeatureInactive(holder);
            finishFeatureAccounting(holder, proto, startNanos);
            IS_DECORATING.set(false);
            return;
        }
        proto.setOwnerThread(Thread.currentThread());
        ThreadLocalWorldView.attachStencil(neighbourhood);
        holder.setFeatureNeighbourhood(neighbourhood);

        try {
            ChunkProviderServer provider = world.getChunkProvider();
            IChunkGenerator generator = WorkerGeneratorContext.get().getChunkGenerator(world);
            if (generator == null && provider != null) {
                generator = provider.chunkGenerator;
            }
            if (generator == null) {
                WorldFlow.LOGGER.warn("[WorldFlow] ChunkGenerator is null for chunk [{}, {}], falling back to main-thread serial", pos.x, pos.z);
                markFeatureInactive(holder);
                fallbackToMainThreadSerial(holder);
                finishFeatureAccounting(holder, proto, startNanos);
                return;
            }
            Random workerRand = WorkerGeneratorContext.get().rand;

            // Ensure fillBiomeArray has run for all proto-chunks in the 3x3 neighbourhood.
            boolean isOtg = generator.getClass().getName().startsWith("com.pg85.otg.");
            if (isOtg) {
                com.pg85.otg.forge.world.ForgeWorld forgeWorld = WorkerGeneratorContext.get().getForgeWorld(world, generator);
                if (forgeWorld != null && neighbourhood != null) {
                    for (ProtoChunk p : neighbourhood) {
                        if (p != null) {
                            p.ensureBiomesFilled(forgeWorld);
                        }
                    }
                }
            }

            if (holder.isAbandoned()) {
                markFeatureInactive(holder);
                finishFeatureAccounting(holder, proto, startNanos);
                return;
            }
            // PopulateChunkEvent.Pre/Post are fired by the chunk generator itself at the exact
            // stock Forge/OTG points: vanilla generators fire them inside populate() with
            // generator.rand seeded from the chunk seed; OTG ObjectSpawner fires them via
            // OTG.firePopulationStartEvent/EndEvent with OTG's resource-seeded rand. Firing
            // extra events here/PublishManager would double-deliver listeners and corrupt RNG.

            // 2. Standard population (ores, flora, structures).
            GeneratorSafetyLevel genSafety = CompatRegistry.INSTANCE.getSafetyLevel(generator);
            boolean otgParallel = isOtg && OTGParallelContext.canParallelOtgPopulate();
            boolean serializePopulate = (isOtg && !otgParallel) || genSafety == GeneratorSafetyLevel.SERIALIZE;
            if (serializePopulate) {
                this.serializedCount.incrementAndGet();
                recordSerializedGenerator(generator.getClass().getName());
                dispatchSerializedPopulate(holder, world, pos, proto, provider, generator, workerRand,
                        startNanos, ThreadLocalWorldView.getContext(), isOtg);
                return;
            }
            this.parallelCount.incrementAndGet();
            long populateStart = System.nanoTime();
            com.cleanroommc.worldflow.debug.WorldFlowTrace.log("POPULATE_START", "dim", world.provider.getDimension(),
                    "x", pos.x, "z", pos.z, "orderSeq", holder.getOrderSeq(), "fullOrder", holder.getFullOrder(),
                    "generator", generator.getClass().getName(), "isOtg", isOtg, "safety", genSafety);
            try {
                generator.populate(pos.x, pos.z);
            } catch (Throwable t) {
                com.cleanroommc.worldflow.debug.WorldFlowTrace.log("POPULATE_FAIL", "x", pos.x, "z", pos.z,
                        "orderSeq", holder.getOrderSeq(), "err", t);
                handleFeatureFailure(holder, world, proto, startNanos, t);
                return;
            }
            if (isOtg) {
                this.totalOtgPopulateNanos.addAndGet(System.nanoTime() - populateStart);
                this.otgPopulateCount.incrementAndGet();
            }
            com.cleanroommc.worldflow.debug.WorldFlowTrace.log("POPULATE_END", "dim", world.provider.getDimension(),
                    "x", pos.x, "z", pos.z, "orderSeq", holder.getOrderSeq(), "fullOrder", holder.getFullOrder(),
                    "generator", generator.getClass().getName(), "durationNs", System.nanoTime() - populateStart);
            if (holder.isAbandoned()) {
                markFeatureInactive(holder);
                finishFeatureAccounting(holder, proto, startNanos);
                return;
            }
            // 3. Forge GameRegistry world generators run as a resumable per-generator state
            // machine: PARALLEL_SAFE runs here, SERIALIZE runs on per-mod actor lanes, UNSAFE
            // is dispatched to the server tick thread. No worker ever blocks on future.get().
            processModWorldGenerators(holder, 0, world, pos, proto, provider, generator, workerRand,
                    ThreadLocalWorldView.getContext(), startNanos);
        } catch (Throwable t) {
            handleFeatureFailure(holder, world, proto, startNanos, t);
        } finally {
            ThreadLocalWorldView.exit();
            IS_DECORATING.set(false);
            proto.clearOwnerThread(Thread.currentThread());
        }
    }

    private void dispatchSerializedPopulate(StatusHolder holder, WorldServer world, ChunkPos pos, ProtoChunk proto,
            ChunkProviderServer chunkProvider, IChunkGenerator generator, Random workerRand,
            long stageStartNanos, ThreadLocalWorldView.GenerationWorkerContext ctx, boolean isOtg) {
        holder.setSerialPending(true);
        final IChunkGenerator fGen = generator;
        final WorldServer fWorld = world;
        final ChunkPos fPos = pos;
        final ChunkProviderServer fProvider = chunkProvider;
        final Random fRand = workerRand;
        final long fStageStart = stageStartNanos;
        final ThreadLocalWorldView.GenerationWorkerContext fCtx = ctx;
        final boolean fOtg = isOtg;
        com.cleanroommc.worldflow.debug.WorldFlowTrace.log("SERPOP_ENQ", "x", fPos.x, "z", fPos.z,
                "orderSeq", holder.getOrderSeq(), "fullOrder", holder.getFullOrder(),
                "class", fGen.getClass().getName());
        Runnable task = () -> {
            if (holder.isDone() || holder.isAbandoned()) {
                markFeatureInactive(holder);
                return;
            }
            ThreadLocalWorldView.enterContext(fCtx);
            ProtoChunk fProto = holder.getProtoChunk();
            fProto.setOwnerThread(Thread.currentThread());
            IS_DECORATING.set(true);
            boolean failed = false;
            long otgStart = fOtg ? System.nanoTime() : 0L;
            com.cleanroommc.worldflow.debug.WorldFlowTrace.log("SERPOP_START", "x", fPos.x, "z", fPos.z,
                    "orderSeq", holder.getOrderSeq(), "fullOrder", holder.getFullOrder(),
                    "class", fGen.getClass().getName());
            try {
                if (!holder.isAbandoned()) {
                    fGen.populate(fPos.x, fPos.z);
                }
            } catch (Throwable t) {
                failed = true;
                com.cleanroommc.worldflow.debug.WorldFlowTrace.log("SERPOP_FAIL", "x", fPos.x, "z", fPos.z,
                        "class", fGen.getClass().getName(), "err", t);
                handleFeatureFailure(holder, fWorld, fProto, fStageStart, t);
            } finally {
                if (fOtg) {
                    this.totalOtgPopulateNanos.addAndGet(System.nanoTime() - otgStart);
                    this.otgPopulateCount.incrementAndGet();
                }
                com.cleanroommc.worldflow.debug.WorldFlowTrace.log("SERPOP_END", "x", fPos.x, "z", fPos.z,
                        "orderSeq", holder.getOrderSeq(), "fullOrder", holder.getFullOrder(),
                        "class", fGen.getClass().getName(), "durationNs", otgStart != 0L ? System.nanoTime() - otgStart : -1L);
                ThreadLocalWorldView.exit();
                fProto.clearOwnerThread(Thread.currentThread());
                IS_DECORATING.set(false);
            }
            if (failed || holder.isDone() || holder.isAbandoned()) {
                if (!failed) {
                    markFeatureInactive(holder);
                }
                return;
            }
            scheduleResumeModWorldGeneration(holder, 0, fWorld, fPos, fGen, fProvider, fRand, fCtx, fStageStart);
        };
        // Release the current worker thread state before handing continuation off.
        proto.clearOwnerThread(Thread.currentThread());
        ThreadLocalWorldView.exit();
        IS_DECORATING.set(false);
        StageExecutors.INSTANCE.executeSerialFallback(task);
    }

    private void scheduleResumeModWorldGeneration(StatusHolder holder, int nextIndex, WorldServer world, ChunkPos pos,
            IChunkGenerator chunkGenerator, ChunkProviderServer chunkProvider, Random rand,
            ThreadLocalWorldView.GenerationWorkerContext ctx, long stageStartNanos) {
        final int fNext = nextIndex;
        final WorldServer fWorld = world;
        final ChunkPos fPos = pos;
        final IChunkGenerator fChunkGenerator = chunkGenerator;
        final ChunkProviderServer fProvider = chunkProvider;
        final Random fRand = rand;
        final ThreadLocalWorldView.GenerationWorkerContext fCtx = ctx;
        final long fStageStart = stageStartNanos;
        GenerationWorkerPool.getInstance().executeFeatures(() -> {
            if (holder.isDone() || holder.isAbandoned()) {
                holder.setSerialPending(false);
                holder.setFeaturesRunning(false);
                markFeatureInactive(holder);
                return;
            }
            holder.setSerialPending(false);
            holder.setFeaturesRunning(true);
            ThreadLocalWorldView.enterContext(fCtx);
            ProtoChunk fProto = holder.getProtoChunk();
            fProto.setOwnerThread(Thread.currentThread());
            try {
                processModWorldGenerators(holder, fNext, fWorld, fPos, fProto, fProvider,
                        fChunkGenerator, fRand, fCtx, fStageStart);
            } catch (Throwable t) {
                handleFeatureFailure(holder, fWorld, fProto, fStageStart, t);
            } finally {
                ThreadLocalWorldView.exit();
                IS_DECORATING.set(false);
                fProto.clearOwnerThread(Thread.currentThread());
            }
        }, holder.getPriorityScore() + PRIORITY_CONTINUATION_BOOST);
    }

    private static Random newSeededWorldGenRandom(WorldServer world, int chunkX, int chunkZ) {
        long worldSeed = world.getSeed();
        Random fmlRandom = new Random(worldSeed);
        long xSeed = fmlRandom.nextLong() >> 2 + 1L;
        long zSeed = fmlRandom.nextLong() >> 2 + 1L;
        long chunkSeed = (xSeed * chunkX + zSeed * chunkZ) ^ worldSeed;
        fmlRandom.setSeed(chunkSeed);
        return fmlRandom;
    }

    private void processModWorldGenerators(StatusHolder holder, int startIndex, WorldServer world, ChunkPos pos,
            ProtoChunk proto, ChunkProviderServer chunkProvider, IChunkGenerator chunkGenerator, Random rand,
            ThreadLocalWorldView.GenerationWorkerContext ctx, long stageStartNanos) {
        IS_DECORATING.set(true);
        proto.setOwnerThread(Thread.currentThread());
        holder.setFeaturesRunning(true);
        try {
            List<IWorldGenerator> list = resolveSortedGenerators();
            if (list == null) {
                if (!holder.isAbandoned()) {
                    try {
                        GameRegistry.generateWorld(pos.x, pos.z, world, chunkGenerator, chunkProvider);
                    } catch (Throwable t) {
                        if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
                        WorldFlow.LOGGER.warn("[WorldFlow] GameRegistry.generateWorld failed in chunk [{}, {}]", pos.x, pos.z, t);
                    }
                }
            } else {
                boolean strictGlobalModOrder = false;
                if (strictGlobalModOrder && startIndex < list.size()) {
                    int firstNonSafe = -1;
                    GeneratorSafetyLevel firstLevel = null;
                    for (int i = startIndex; i < list.size(); i++) {
                        IWorldGenerator g = list.get(i);
                        if (g == null) continue;
                        GeneratorSafetyLevel lvl = CompatRegistry.INSTANCE.getSafetyLevel(g);
                        if (lvl != GeneratorSafetyLevel.PARALLEL_SAFE) {
                            firstNonSafe = i;
                            firstLevel = lvl;
                            break;
                        }
                    }
                    if (firstNonSafe >= 0 && firstLevel == GeneratorSafetyLevel.SERIALIZE) {
                        dispatchGlobalWorldGeneratorBatch(holder, startIndex, list, world, pos, proto,
                                chunkProvider, chunkGenerator, rand, ctx, stageStartNanos);
                        return;
                    }
                }
                long worldSeed = world.getSeed();
                Random fmlRandom = new Random(worldSeed);
                long xSeed = fmlRandom.nextLong() >> 2 + 1L;
                long zSeed = fmlRandom.nextLong() >> 2 + 1L;
                long chunkSeed = (xSeed * pos.x + zSeed * pos.z) ^ worldSeed;
                for (int i = startIndex; i < list.size(); i++) {
                    IWorldGenerator generator = list.get(i);
                    if (generator == null) {
                        continue;
                    }
                    if (holder.isAbandoned()) {
                        markFeatureInactive(holder);
                        finishFeatureAccounting(holder, proto, stageStartNanos);
                        return;
                    }
                    fmlRandom.setSeed(chunkSeed);
                    GeneratorSafetyLevel safety = CompatRegistry.INSTANCE.getSafetyLevel(generator);
                    if (safety == GeneratorSafetyLevel.PARALLEL_SAFE) {
                        this.parallelCount.incrementAndGet();
                        long genStart = System.nanoTime();
                        try {
                            try {
                                generator.generate(fmlRandom, pos.x, pos.z, world, chunkGenerator, chunkProvider);
                            } catch (Throwable t) {
                                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
                                com.cleanroommc.worldflow.debug.WorldFlowTrace.log("MODGEN_FAIL", "x", pos.x, "z", pos.z,
                                        "index", i, "class", generator.getClass().getName(), "err", t);
                                WorldFlow.LOGGER.warn("[WorldFlow] Generator {} failed in chunk [{}, {}]; continuing with remaining generators",
                                        generator.getClass().getName(), pos.x, pos.z, t);
                            }
                        } finally {
                            long genDur = System.nanoTime() - genStart;
                            recordGeneratorTime(generator.getClass().getName(), genDur);
                            if (genDur >= 100_000L) {
                                com.cleanroommc.worldflow.debug.WorldFlowTrace.log("MODGEN_END", "x", pos.x, "z", pos.z,
                                        "orderSeq", holder.getOrderSeq(), "fullOrder", holder.getFullOrder(), "index", i,
                                        "class", generator.getClass().getName(), "safety", safety, "durationNs", genDur, "batch", false);
                            }
                        }
                    } else if (safety == GeneratorSafetyLevel.SERIALIZE) {
                        dispatchSerializedWorldGenerator(holder, i + 1, generator, world, pos, proto,
                                chunkProvider, chunkGenerator, rand, ctx, stageStartNanos);
                        return;
                    } else {
                        dispatchUnsafeWorldGenerator(holder, i + 1, generator, world, pos, proto,
                                chunkProvider, chunkGenerator, rand, ctx, stageStartNanos);
                        return;
                    }
                }
            }
            if (holder.isAbandoned()) {
                markFeatureInactive(holder);
                finishFeatureAccounting(holder, proto, stageStartNanos);
                return;
            }
            finishFeatureStage(holder, world, pos, proto, stageStartNanos);
        } catch (Throwable t) {
            handleFeatureFailure(holder, world, proto, stageStartNanos, t);
        } finally {
            ThreadLocalWorldView.exit();
            IS_DECORATING.set(false);
            proto.clearOwnerThread(Thread.currentThread());
        }
    }

    private void dispatchSerializedWorldGenerator(StatusHolder holder, int nextIndex, IWorldGenerator generator,
            WorldServer world, ChunkPos pos, ProtoChunk proto, ChunkProviderServer chunkProvider,
            IChunkGenerator chunkGenerator, Random rand, ThreadLocalWorldView.GenerationWorkerContext ctx,
            long stageStartNanos) {
        final int fNext = nextIndex;
        final IWorldGenerator fGen = generator;
        final WorldServer fWorld = world;
        final ChunkPos fPos = pos;
        final ChunkProviderServer fProvider = chunkProvider;
        final IChunkGenerator fChunkGenerator = chunkGenerator;
        final Random fRand = rand;
        final ThreadLocalWorldView.GenerationWorkerContext fCtx = ctx;
        final long fStageStart = stageStartNanos;
        holder.setNextGeneratorIndex(fNext);
        holder.setSerialPending(true);
        this.serializedCount.incrementAndGet();
        recordSerializedGenerator(fGen.getClass().getName());
        com.cleanroommc.worldflow.debug.WorldFlowTrace.log("SERGEN_ENQ", "x", fPos.x, "z", fPos.z,
                "orderSeq", holder.getOrderSeq(), "fullOrder", holder.getFullOrder(),
                "class", fGen.getClass().getName());

        Runnable laneTask = () -> {
            if (holder.isDone() || holder.isAbandoned()) {
                markFeatureInactive(holder);
                return;
            }
            ThreadLocalWorldView.enterContext(fCtx);
            ProtoChunk fProto = holder.getProtoChunk();
            fProto.setOwnerThread(Thread.currentThread());
            IS_DECORATING.set(true);
            boolean failed = false;
            long genStart = System.nanoTime();
            com.cleanroommc.worldflow.debug.WorldFlowTrace.log("MODGEN_START", "x", fPos.x, "z", fPos.z,
                    "orderSeq", holder.getOrderSeq(), "fullOrder", holder.getFullOrder(),
                    "class", fGen.getClass().getName(), "safety", "SERIALIZE", "batch", false);
            try {
                if (!holder.isAbandoned()) {
                    Random genRandom = newSeededWorldGenRandom(fWorld, fPos.x, fPos.z);
                    fGen.generate(genRandom, fPos.x, fPos.z, fWorld, fChunkGenerator, fProvider);
                }
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) {
                    failed = true;
                    com.cleanroommc.worldflow.debug.WorldFlowTrace.log("MODGEN_FAIL", "x", fPos.x, "z", fPos.z,
                            "class", fGen.getClass().getName(), "err", t);
                    handleFeatureFailure(holder, fWorld, fProto, fStageStart, t);
                } else {
                    com.cleanroommc.worldflow.debug.WorldFlowTrace.log("MODGEN_FAIL", "x", fPos.x, "z", fPos.z,
                            "class", fGen.getClass().getName(), "err", t);
                    WorldFlow.LOGGER.warn("[WorldFlow] Generator {} failed in chunk [{}, {}]; continuing with remaining generators",
                            fGen.getClass().getName(), fPos.x, fPos.z, t);
                }
            } finally {
                long genDur = System.nanoTime() - genStart;
                recordGeneratorTime(fGen.getClass().getName(), genDur);
                com.cleanroommc.worldflow.debug.WorldFlowTrace.log("MODGEN_END", "x", fPos.x, "z", fPos.z,
                        "orderSeq", holder.getOrderSeq(), "fullOrder", holder.getFullOrder(),
                        "class", fGen.getClass().getName(), "durationNs", genDur, "batch", false);
                ThreadLocalWorldView.exit();
                fProto.clearOwnerThread(Thread.currentThread());
                IS_DECORATING.set(false);
            }
            if (failed || holder.isDone() || holder.isAbandoned()) {
                if (!failed) {
                    markFeatureInactive(holder);
                }
                return;
            }
            scheduleResumeModWorldGeneration(holder, fNext, fWorld, fPos, fChunkGenerator, fProvider, fRand, fCtx, fStageStart);
        };

        // Release current worker thread state before handing the continuation off.
        proto.clearOwnerThread(Thread.currentThread());
        ThreadLocalWorldView.exit();
        IS_DECORATING.set(false);
        // Dedicated fallback lane (WorldFlow-Serial-0): never shares worldGenPool!
        StageExecutors.INSTANCE.executeSerialFallback(laneTask);
    }

    /**
     * Global request-ordered batch for stateful mod world generators. Executes the remaining
     * Forge sortedGeneratorList entries for one chunk as a single ordered lane task so the
     * global lane cannot interleave another chunk between two generators of the same chunk.
     * Stops before an UNSAFE generator and resumes the normal main-thread dispatch path.
     */
    private void dispatchGlobalWorldGeneratorBatch(StatusHolder holder, int startIndex,
            List<IWorldGenerator> list, WorldServer world, ChunkPos pos, ProtoChunk proto,
            ChunkProviderServer chunkProvider, IChunkGenerator chunkGenerator, Random rand,
            ThreadLocalWorldView.GenerationWorkerContext ctx, long stageStartNanos) {
        final int fStart = startIndex;
        final List<IWorldGenerator> fList = list;
        final WorldServer fWorld = world;
        final ChunkPos fPos = pos;
        final ChunkProviderServer fProvider = chunkProvider;
        final IChunkGenerator fChunkGenerator = chunkGenerator;
        final Random fRand = rand;
        final ThreadLocalWorldView.GenerationWorkerContext fCtx = ctx;
        final long fStageStart = stageStartNanos;
        holder.setNextGeneratorIndex(fStart);
        holder.setSerialPending(true);
        Runnable batchTask = () -> {
            if (holder.isDone() || holder.isAbandoned()) {
                markFeatureInactive(holder);
                return;
            }
            ThreadLocalWorldView.enterContext(fCtx);
            ProtoChunk fProto = holder.getProtoChunk();
            fProto.setOwnerThread(Thread.currentThread());
            IS_DECORATING.set(true);
            boolean failed = false;
            int nextIndex = fStart;
            try {
                com.cleanroommc.worldflow.debug.WorldFlowTrace.log("MODBATCH_START", "x", fPos.x, "z", fPos.z,
                        "orderSeq", holder.getOrderSeq(), "fullOrder", holder.getFullOrder(),
                        "startIndex", fStart, "count", fList.size());
                long worldSeed = fWorld.getSeed();
                Random fmlRandom = new Random(worldSeed);
                long xSeed = fmlRandom.nextLong() >> 2 + 1L;
                long zSeed = fmlRandom.nextLong() >> 2 + 1L;
                long chunkSeed = (xSeed * fPos.x + zSeed * fPos.z) ^ worldSeed;
                for (int i = fStart; i < fList.size(); i++) {
                    IWorldGenerator generator = fList.get(i);
                    if (generator == null) {
                        nextIndex = i + 1;
                        continue;
                    }
                    if (holder.isAbandoned()) {
                        nextIndex = i;
                        break;
                    }
                    GeneratorSafetyLevel safety = CompatRegistry.INSTANCE.getSafetyLevel(generator);
                    if (safety == GeneratorSafetyLevel.UNSAFE) {
                        // Hand off to the normal per-generator main-thread path at this index.
                        nextIndex = i;
                        break;
                    }
                    if (safety == GeneratorSafetyLevel.SERIALIZE) {
                        this.serializedCount.incrementAndGet();
                        recordSerializedGenerator(generator.getClass().getName());
                    } else {
                        this.parallelCount.incrementAndGet();
                    }
                    fmlRandom.setSeed(chunkSeed);
                    long genStart = System.nanoTime();
                    com.cleanroommc.worldflow.debug.WorldFlowTrace.log("MODGEN_START", "x", fPos.x, "z", fPos.z,
                            "orderSeq", holder.getOrderSeq(), "fullOrder", holder.getFullOrder(), "index", i,
                            "class", generator.getClass().getName(), "safety", safety, "batch", true);
                    try {
                        generator.generate(fmlRandom, fPos.x, fPos.z, fWorld, fChunkGenerator, fProvider);
                    } catch (Throwable t) {
                        if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
                        com.cleanroommc.worldflow.debug.WorldFlowTrace.log("MODGEN_FAIL", "x", fPos.x, "z", fPos.z,
                                "index", i, "class", generator.getClass().getName(), "err", t);
                        WorldFlow.LOGGER.warn("[WorldFlow] Generator {} failed in chunk [{}, {}]; continuing with remaining generators",
                                generator.getClass().getName(), fPos.x, fPos.z, t);
                    } finally {
                        long genDur = System.nanoTime() - genStart;
                        recordGeneratorTime(generator.getClass().getName(), genDur);
                        com.cleanroommc.worldflow.debug.WorldFlowTrace.log("MODGEN_END", "x", fPos.x, "z", fPos.z,
                                "orderSeq", holder.getOrderSeq(), "fullOrder", holder.getFullOrder(), "index", i,
                                "class", generator.getClass().getName(), "safety", safety, "durationNs", genDur, "batch", true);
                    }
                    nextIndex = i + 1;
                    holder.setNextGeneratorIndex(nextIndex);
                }
                com.cleanroommc.worldflow.debug.WorldFlowTrace.log("MODBATCH_END", "x", fPos.x, "z", fPos.z,
                        "orderSeq", holder.getOrderSeq(), "fullOrder", holder.getFullOrder(),
                        "nextIndex", nextIndex, "count", fList.size());
            } catch (Throwable t) {
                failed = true;
                handleFeatureFailure(holder, fWorld, fProto, fStageStart, t);
            } finally {
                ThreadLocalWorldView.exit();
                fProto.clearOwnerThread(Thread.currentThread());
                IS_DECORATING.set(false);
            }
            if (failed || holder.isDone() || holder.isAbandoned()) {
                if (!failed) {
                    markFeatureInactive(holder);
                }
                return;
            }
            scheduleResumeModWorldGeneration(holder, nextIndex, fWorld, fPos, fChunkGenerator, fProvider,
                    fRand, fCtx, fStageStart);
        };
        proto.clearOwnerThread(Thread.currentThread());
        ThreadLocalWorldView.exit();
        IS_DECORATING.set(false);
        long orderKey = holder.getFullOrder() > 0L ? holder.getFullOrder() : holder.getOrderSeq();
        SerializedLanePool.INSTANCE.executeOrdered("global-worldgen-ordered", orderKey, batchTask);
    }

    private void dispatchUnsafeWorldGenerator(StatusHolder holder, int nextIndex, IWorldGenerator generator,
            WorldServer world, ChunkPos pos, ProtoChunk proto, ChunkProviderServer chunkProvider,
            IChunkGenerator chunkGenerator, Random rand, ThreadLocalWorldView.GenerationWorkerContext ctx,
            long stageStartNanos) {
        final int fNext = nextIndex;
        final IWorldGenerator fGen = generator;
        final WorldServer fWorld = world;
        final ChunkPos fPos = pos;
        final ChunkProviderServer fProvider = chunkProvider;
        final IChunkGenerator fChunkGenerator = chunkGenerator;
        final Random fRand = rand;
        final ThreadLocalWorldView.GenerationWorkerContext fCtx = ctx;
        final long fStageStart = stageStartNanos;

        holder.setNextGeneratorIndex(fNext);
        holder.setSerialPending(true);
        this.serializedCount.incrementAndGet();
        recordSerializedGenerator(fGen.getClass().getName());

        Runnable serverTask = () -> {
            if (holder.isDone() || holder.isAbandoned()) {
                holder.setSerialPending(false);
                markFeatureInactive(holder);
                return;
            }
            ThreadLocalWorldView.enterContext(fCtx);
            ProtoChunk fProto = holder.getProtoChunk();
            fProto.setOwnerThread(Thread.currentThread());
            IS_DECORATING.set(true);
            boolean failed = false;
            long genStart = System.nanoTime();
            com.cleanroommc.worldflow.debug.WorldFlowTrace.log("MODGEN_START", "x", fPos.x, "z", fPos.z,
                    "orderSeq", holder.getOrderSeq(), "fullOrder", holder.getFullOrder(),
                    "class", fGen.getClass().getName(), "safety", "UNSAFE", "mainThread", fWorld.isCallingFromMinecraftThread(), "batch", false);
            try {
                if (!holder.isAbandoned()) {
                    Random genRandom = newSeededWorldGenRandom(fWorld, fPos.x, fPos.z);
                    fGen.generate(genRandom, fPos.x, fPos.z, fWorld, fChunkGenerator, fProvider);
                }
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) {
                    failed = true;
                    IS_DECORATING.set(false);
                    com.cleanroommc.worldflow.debug.WorldFlowTrace.log("MODGEN_FAIL", "x", fPos.x, "z", fPos.z,
                            "class", fGen.getClass().getName(), "err", t);
                    handleFeatureFailure(holder, fWorld, fProto, fStageStart, t);
                } else {
                    com.cleanroommc.worldflow.debug.WorldFlowTrace.log("MODGEN_FAIL", "x", fPos.x, "z", fPos.z,
                            "class", fGen.getClass().getName(), "err", t);
                    WorldFlow.LOGGER.warn("[WorldFlow] UNSAFE generator {} failed in chunk [{}, {}]; continuing",
                            fGen.getClass().getName(), fPos.x, fPos.z, t);
                }
            } finally {
                long genDur = System.nanoTime() - genStart;
                recordGeneratorTime(fGen.getClass().getName(), genDur);
                com.cleanroommc.worldflow.debug.WorldFlowTrace.log("MODGEN_END", "x", fPos.x, "z", fPos.z,
                        "orderSeq", holder.getOrderSeq(), "fullOrder", holder.getFullOrder(),
                        "class", fGen.getClass().getName(), "durationNs", genDur, "batch", false);
                ThreadLocalWorldView.exit();
                fProto.clearOwnerThread(Thread.currentThread());
                IS_DECORATING.set(false);
            }
            if (failed || holder.isDone() || holder.isAbandoned()) {
                if (!failed) {
                    markFeatureInactive(holder);
                }
                return;
            }
            scheduleResumeModWorldGeneration(holder, fNext, fWorld, fPos, fChunkGenerator, fProvider, fRand, fCtx, fStageStart);
        };

        proto.clearOwnerThread(Thread.currentThread());
        ThreadLocalWorldView.exit();
        IS_DECORATING.set(false);
        if (fWorld.isCallingFromMinecraftThread()) {
            serverTask.run();
        } else {
            try {
                fWorld.addScheduledTask(serverTask);
            } catch (Throwable t) {
                handleFeatureFailure(holder, fWorld, proto, fStageStart, t);
            }
        }
    }

    private void finishFeatureStage(StatusHolder holder, WorldServer world, ChunkPos pos, ProtoChunk proto, long stageStartNanos) {
        long wfFinishStart = System.nanoTime();
        long wfFlushNanos = 0L, wfSanitizeNanos = 0L, wfLightNanos = 0L;
        int wfFlushCount = 0;
        if (holder.isAbandoned() || holder.isDone()) {
            markFeatureInactive(holder);
            finishFeatureAccounting(holder, proto, stageStartNanos);
            clearCenterReservation(holder);
            holder.releaseRegionLockToken();
            drainDeferredRegionLocks(holder.getDimension());
            return;
        }
        // Keep this holder marked active through lighting/delta commit. Overlapping 3x3
        // stencils (Chebyshev center distance <= 2) are mutually exclusive while active, so
        // no other feature writer can mutate neighbor proto chunks or light state that the
        // lighting snapshot reads/writes. completeWriter() releases the active mark below.
        WorldFlowAssertions.check(holder.getOrderSeq() > 0L && isFeatureWriterActive(holder.getOrderSeq()),
                "finishFeatureStage called without active feature order for [" + pos + "]");
        proto.setTerrainPopulated(true);
        // Apply staged structure blocks here, on the worker, while the chunk is still
        // private. Doing it in publishChunk cost ~10-36ms of main-thread time per chunk.
        try {
            long wfT = System.nanoTime();
            long finishLimit = Math.min(holder.getOrderSeq() + 1L,
                    this.minActiveFeatureOrderExcluding(holder.getOrderSeq()));
            wfFlushCount = proto.flushStagedBlocksBefore(world, finishLimit);
            wfFlushNanos = System.nanoTime() - wfT;
        } catch (Throwable flushErr) {
            WorldFlow.LOGGER.debug("[WorldFlow] Off-thread block flush failed for chunk [{}, {}]", pos.x, pos.z, flushErr);
        }
        try {
            long wfT = System.nanoTime();
            PublishManager.sanitizeChunkTileEntities(proto.getChunk());
            wfSanitizeNanos = System.nanoTime() - wfT;
        } catch (Throwable t) {
            com.cleanroommc.worldflow.debug.SilentErrorTracker.record("finishFeatureStage.sanitizeTE", t);
        }
        // Release the FEATURES AsyncRegionLock immediately so neighboring chunks can enter
        // FEATURES with zero blocking; parked FEATURES_DONE holders do not count against
        // the FULL admission window.
        boolean skipLight = ModConfig.CONCURRENCY != null && ModConfig.CONCURRENCY.skipPublishLighting;
        boolean decoupleLight = !skipLight
                && !world.isCallingFromMinecraftThread()
                && (ModConfig.CONCURRENCY == null || ModConfig.CONCURRENCY.decoupleLightStage);
        if (decoupleLight) {
            com.cleanroommc.worldflow.debug.WorldFlowTrace.log("FEAT_END", "dim", world.provider.getDimension(),
                    "x", pos.x, "z", pos.z, "orderSeq", holder.getOrderSeq(), "fullOrder", holder.getFullOrder(),
                    "stageDurationNs", System.nanoTime() - stageStartNanos,
                    "finishDurationNs", System.nanoTime() - wfFinishStart,
                    "flushStagedCount", wfFlushCount, "flushNs", wfFlushNanos,
                    "sanitizeNs", wfSanitizeNanos, "lightNs", 0L, "skipLight", false, "lightDecoupled", true);
            // Release FEATURES lock & active writer marker immediately so neighbors can proceed.
            markFeatureInactive(holder);
            holder.setFeaturesRunning(false);
            holder.setSerialPending(false);
            holder.setNextGeneratorIndex(0);
            proto.clearOwnerThread(Thread.currentThread());
            long lockHoldNs = System.nanoTime() - stageStartNanos;
            if (lockHoldNs >= RLOCK_SLOW_HOLD_NANOS) {
                WorldFlow.LOGGER.warn("[WF-RLOCK-SLOW] dim={} chunk=[{}, {}] holdMs={} stage=FEATURES orderSeq={}",
                        world.provider.getDimension(), pos.x, pos.z, lockHoldNs / 1_000_000L, holder.getOrderSeq());
            }
            holder.setCurrentStatus(ChunkStatus.FEATURES_DONE);
            holder.markFeaturesDone();
            trackFeaturesDoneAdded(holder);
            holder.getFeaturesDoneFuture().complete(proto.getChunk());
            clearCenterReservation(holder);
            holder.releaseRegionLockToken();
            drainDeferredRegionLocks(holder.getDimension());
            drainPendingRequests();
            notifyNeighboursFeaturesDone(world, pos.x, pos.z);
            checkAndScheduleLight(holder);
            return;
        }
        holder.setCurrentStatus(ChunkStatus.FEATURES_DONE);
        holder.markFeaturesDone();
        holder.getFeaturesDoneFuture().complete(proto.getChunk());
        notifyNeighboursFeaturesDone(world, pos.x, pos.z);
        try {
            wfFlushCount += proto.flushStagedBlocksBefore(world, Long.MAX_VALUE);
        } catch (Throwable t) {
            com.cleanroommc.worldflow.debug.SilentErrorTracker.record("finishFeatureStage.flushStaged", t);
        }
        if (!skipLight) {
            holder.setLitWithCompleteNeighbours(areAllNeighborsFeaturesDoneOrLoaded(holder));
            wfLightNanos = runWorkerLightPass(holder, world, pos, proto);
        }
        if (com.cleanroommc.worldflow.debug.WorldFlowTrace.fingerprintsEnabled() && proto.getChunk() != null) {
            computeWorkerFingerprint(world, pos, holder, proto.getChunk());
        }
        if (ModConfig.CONCURRENCY == null || ModConfig.CONCURRENCY.enableAsyncChunkSend) {
            com.cleanroommc.worldflow.pipeline.net.AsyncChunkPacketBuilder.buildIfRequested(holder, world, proto.getChunk());
        }
        com.cleanroommc.worldflow.debug.WorldFlowTrace.log("FEAT_END", "dim", world.provider.getDimension(),
                "x", pos.x, "z", pos.z, "orderSeq", holder.getOrderSeq(), "fullOrder", holder.getFullOrder(),
                "stageDurationNs", System.nanoTime() - stageStartNanos,
                "finishDurationNs", System.nanoTime() - wfFinishStart,
                "flushStagedCount", wfFlushCount, "flushNs", wfFlushNanos,
                "sanitizeNs", wfSanitizeNanos, "lightNs", wfLightNanos, "skipLight", skipLight, "lightDecoupled", false);
        holder.setCurrentStatus(ChunkStatus.LIGHT);
        holder.getWorkerDoneFuture().complete(proto.getChunk());
        finishFeatureAccounting(holder, proto, stageStartNanos);
        completeWriter(holder);
    }

    private long runWorkerLightPass(StatusHolder holder, WorldServer world, ChunkPos pos, ProtoChunk proto) {
        long lightStart = System.nanoTime();
        boolean alfheim = ThreadLocalWorldView.isAlfheimPresent();
        try {
            if (ThreadLocalWorldView.beginLighting(world, proto, holder.getOrderSeq()) && proto.getChunk() != null) {
                proto.getChunk().checkLight();
                if (alfheim) {
                    // Fixes L1: flush queued SKY and BLOCK updates on the worker's isolated engine.
                    com.cleanroommc.worldflow.pipeline.lighting.AlfheimThreadLocalLight.processAllForWorker(world);
                }
                // Flood drained cross-chunk border seeds strictly inside centerChunk so light from
                // neighbors that ran LIGHT earlier never clips sharply at the chunk boundary.
                ThreadLocalWorldView.propagateDrainedSeedsToCenter();
            }
        } catch (Throwable lightErr) {
            com.cleanroommc.worldflow.pipeline.lighting.AlfheimThreadLocalLight.LIGHT_ERROR_COUNT.incrementAndGet();
            WorldFlow.LOGGER.debug("[WorldFlow] Off-thread lighting failed for chunk [{}, {}]", pos.x, pos.z, lightErr);
        } finally {
            if (alfheim) {
                com.cleanroommc.worldflow.pipeline.lighting.AlfheimThreadLocalLight.clearQueuesForWorker(world);
            }
            ThreadLocalWorldView.commitAndEndLighting();
            long dur = System.nanoTime() - lightStart;
            PublishManager.INSTANCE.totalLightNanos.addAndGet(dur);
            PublishManager.INSTANCE.totalLightCount.incrementAndGet();
            boolean lp = proto.getChunk() != null && proto.getChunk().isLightPopulated();
            com.cleanroommc.worldflow.pipeline.lighting.AlfheimThreadLocalLight.recordLightPass(dur, lp);
        }
        return System.nanoTime() - lightStart;
    }

    private void computeWorkerFingerprint(WorldServer world, ChunkPos pos, StatusHolder holder, Chunk chunk) {
        try {
            long fpStart = System.nanoTime();
            com.cleanroommc.worldflow.debug.ChunkFingerprint.Digest d =
                    com.cleanroommc.worldflow.debug.ChunkFingerprint.digest(chunk);
            com.cleanroommc.worldflow.debug.WorldFlowTrace.logFingerprint(pos.x, pos.z, d,
                    System.nanoTime() - fpStart, "worker dim=" + world.provider.getDimension()
                            + " orderSeq=" + holder.getOrderSeq() + " fullOrder=" + holder.getFullOrder()
                            + " planOrder=" + holder.getPlanOrder());
        } catch (Throwable fpErr) {
            com.cleanroommc.worldflow.debug.WorldFlowTrace.log("FP_ERROR", "x", pos.x, "z", pos.z, "err", fpErr);
        }
    }

    private boolean areAllNeighborsFeaturesDoneOrLoaded(StatusHolder holder) {
        if (holder == null || holder.getWorld() == null) {
            return false;
        }
        WorldServer world = holder.getWorld();
        int dim = holder.getDimension();
        int cx = holder.getPos().x;
        int cz = holder.getPos().z;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) continue;
                int nx = cx + dx;
                int nz = cz + dz;
                if (worldflow$loadedChunk(world, nx, nz) != null) {
                    continue;
                }
                if (com.cleanroommc.worldflow.pipeline.isolation.PublishedChunkMirror.get(world, nx, nz) != null) {
                    continue;
                }
                StatusHolder nHolder = this.inFlight.get(DimChunkKey.of(dim, nx, nz));
                if (nHolder == null || (!nHolder.isFeaturesDone() && !nHolder.isDone())) {
                    return false;
                }
            }
        }
        return true;
    }

    private void notifyNeighboursFeaturesDone(WorldServer world, int cx, int cz) {
        if (world == null) {
            return;
        }
        int dim = DimChunkKey.dimOf(world);
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) continue;
                StatusHolder nHolder = this.inFlight.get(DimChunkKey.of(dim, cx + dx, cz + dz));
                if (nHolder != null && nHolder.isFeaturesDone() && !nHolder.isLightScheduled()
                        && !nHolder.isWorkerDone() && !nHolder.isDone() && !nHolder.isAbandoned()) {
                    checkAndScheduleLight(nHolder);
                }
            }
        }
    }

    /**
     * Strict 3x3 FEATURES_DONE barrier before running LIGHT and encoding SPacketChunkData.
     * Waits for every in-flight or queued FULL neighbor in 3x3 to reach FEATURES_DONE
     * (never expands non-FULL halos, preventing infinite wavefront growth).
     * Acyclic & deadlock-free: FEATURES_DONE releases its region lock immediately and
     * sits outside the normal FULL admission cap.
     */
    private void checkAndScheduleLight(StatusHolder holder) {
        if (holder == null || holder.isDone() || holder.isAbandoned()
                || holder.isWorkerDone() || holder.isLightScheduled()) {
            return;
        }
        if (!holder.isFeaturesDone()) {
            return;
        }
        WorldServer world = holder.getWorld();
        ChunkPos pos = holder.getPos();
        int dim = holder.getDimension();
        int cx = pos.x;
        int cz = pos.z;

        boolean allReady = true;
        boolean completeNeighbours = true;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) continue;
                int nx = cx + dx;
                int nz = cz + dz;
                if (worldflow$loadedChunk(world, nx, nz) != null
                        || com.cleanroommc.worldflow.pipeline.isolation.PublishedChunkMirror.get(world, nx, nz) != null) {
                    continue;
                }
                long nRawKey = ChunkPos.asLong(nx, nz);
                DimChunkKey nKey = DimChunkKey.of(dim, nRawKey);
                StatusHolder nHolder = this.inFlight.get(nKey);
                if (nHolder != null) {
                    if (nHolder.isFeaturesDone() || nHolder.isDone() || nHolder.isAbandoned()) {
                        continue;
                    }
                    if (nHolder.getTargetStatus() == ChunkStatus.FULL) {
                        allReady = false;
                        if (nHolder.getCurrentStatus() == ChunkStatus.EMPTY && nHolder.markBaseGenScheduled()) {
                            GenerationWorkerPool.getInstance().executeBaseGen(nHolder, () -> executeBaseGeneration(nHolder));
                        }
                        if (holder.markLightWaitKey(nRawKey)) {
                            nHolder.getFeaturesDoneFuture().whenComplete((c, t) -> {
                                if (!holder.isDone() && !holder.isAbandoned() && !holder.isLightScheduled()) {
                                    checkAndScheduleLight(holder);
                                }
                            });
                        }
                    } else {
                        completeNeighbours = false;
                    }
                    continue;
                }
                StatusHolder nPending = this.pendingRequests.get(nKey);
                if (nPending != null && nPending.getTargetStatus() == ChunkStatus.FULL
                        && !nPending.isDone() && !nPending.isAbandoned()) {
                    allReady = false;
                    // Always allow closing an open 3x3 barrier around a FEATURES_DONE chunk
                    // using the activeFull bound so parked chunks drain instead of timing out.
                    int barrierPromoteCap = getMaxInFlightWindow() + Math.max(16, GenerationWorkerPool.getMaxTotalWorkers() * 2);
                    if (activeFullInFlightCount() < barrierPromoteCap) {
                        this.promotePending(nKey, nPending);
                    }
                    if (holder.markLightWaitKey(nRawKey)) {
                        nPending.getFeaturesDoneFuture().whenComplete((c, t) -> {
                            if (!holder.isDone() && !holder.isAbandoned() && !holder.isLightScheduled()) {
                                checkAndScheduleLight(holder);
                            }
                        });
                    }
                    continue;
                }
                // Outside the FULL requested set (CARVERS halo or unrequested border chunk).
                completeNeighbours = false;
            }
        }

        if (!allReady) {
            long fdAt = holder.getFeaturesDoneNanos();
            if (fdAt > 0L && (System.nanoTime() - fdAt) < LIGHT_BARRIER_MAX_WAIT_NANOS) {
                return;
            }
            completeNeighbours = false;
            com.cleanroommc.worldflow.debug.WorldFlowTrace.log("LIGHT_BARRIER_TIMEOUT",
                    "dim", dim, "x", cx, "z", cz, "orderSeq", holder.getOrderSeq(),
                    "waitedMs", fdAt > 0L ? (System.nanoTime() - fdAt) / 1_000_000L : -1L);
        }

        if (!holder.markLightScheduled()) {
            return;
        }
        holder.clearLightWaitKeys();
        holder.setLitWithCompleteNeighbours(completeNeighbours);

        // Rebuild a fresh 3x3 stencil snapshot so LIGHT sees every neighbor's finalized FEATURES blocks.
        ProtoChunk[] baseStencil = holder.getFeatureNeighbourhood();
        ProtoChunk[] lightStencil = new ProtoChunk[9];
        lightStencil[4] = holder.getProtoChunk();
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) continue;
                int slot = (dx + 1) * 3 + (dz + 1);
                int nx = cx + dx;
                int nz = cz + dz;
                if (worldflow$loadedChunk(world, nx, nz) != null) {
                    continue;
                }
                DimChunkKey nKey = DimChunkKey.of(dim, nx, nz);
                StatusHolder nHolder = this.inFlight.get(nKey);
                if (nHolder != null && nHolder.getProtoChunk() != null && nHolder.getProtoChunk().getChunk() != null) {
                    lightStencil[slot] = nHolder.getProtoChunk();
                    continue;
                }
                ProtoChunk cached = this.retainedProtos.get(nKey);
                if (cached == null) cached = this.neighbourCache.get(nKey);
                if (cached != null && cached.getWorld() == world) {
                    lightStencil[slot] = cached;
                    continue;
                }
                if (baseStencil != null && baseStencil[slot] != null && baseStencil[slot].getWorld() == world) {
                    lightStencil[slot] = baseStencil[slot];
                }
            }
        }
        scheduleDecoupledLightStage(holder, world, pos, holder.getProtoChunk(), lightStencil, holder.getFeatureStageStartNanos());
    }

    private void scheduleDecoupledLightStage(StatusHolder holder, WorldServer world, ChunkPos pos,
            ProtoChunk proto, ProtoChunk[] neighbourhood, long featureStartNanos) {
        if (holder.isAbandoned() || holder.isDone()) {
            return;
        }
        final long lockReqAtNanos = System.nanoTime();
        final boolean useRegionLock = ModConfig.CONCURRENCY == null || ModConfig.CONCURRENCY.enableRegionLocking;
        if (useRegionLock) {
            int radius = getRegionLockRadius();
            boolean blocked = hasConflictingReservation(
                    holder.getDimension(), pos.x, pos.z, radius, holder.getOrderSeq(), true);
            AsyncRegionLock.LockToken immediate = blocked
                    ? null
                    : AsyncRegionLock.INSTANCE.tryAcquireLightImmediate(
                            holder.getDimension(), pos.x, pos.z, radius);
            if (immediate != null) {
                clearCenterReservation(holder);
                holder.setRegionLockToken(immediate);
                if (holder.isDone() || holder.isAbandoned() || this.inFlight.get(holder.getDimChunkKey()) != holder) {
                    holder.releaseRegionLockToken();
                    drainDeferredRegionLocks();
                    return;
                }
                try {
                    StageExecutors.INSTANCE.executeLight(holder.getPriorityScore() + PRIORITY_CONTINUATION_BOOST,
                            () -> executeLightStage(holder, world, pos, proto, neighbourhood, featureStartNanos, lockReqAtNanos));
                } catch (Throwable submitErr) {
                    holder.releaseRegionLockToken();
                    drainDeferredRegionLocks();
                    throw submitErr;
                }
                return;
            }
            // Convoy-free deferral for LIGHT too: avoid parking with partial READ slots held
            // against a busy FEATURES writer (event-driven wake on every token release).
            holder.setDeferredRegionLock(true);
            enqueueDeferredLock(holder.getDimension(),
                    new DeferredLockEntry(holder, neighbourhood, lockReqAtNanos, true, featureStartNanos));
            // Close lost-wakeup race if a neighbor finished between tryAcquireLightImmediate and add.
            drainDeferredRegionLocks(holder.getDimension());
        } else {
            StageExecutors.INSTANCE.executeLight(holder, holder.getPriorityScore() + PRIORITY_CONTINUATION_BOOST,
                    () -> executeLightStage(holder, world, pos, proto, neighbourhood, featureStartNanos, lockReqAtNanos));
        }
    }

    private void executeLightStage(StatusHolder holder, WorldServer world, ChunkPos pos,
            ProtoChunk proto, ProtoChunk[] neighbourhood, long featureStartNanos, long queuedAtNanos) {
        if (holder == null || holder.isAbandoned() || holder.isDone()) {
            if (holder != null) {
                holder.releaseRegionLockToken();
            }
            return;
        }
        long queueWaitNs = System.nanoTime() - queuedAtNanos;
        com.cleanroommc.worldflow.pipeline.lighting.AlfheimThreadLocalLight.recordLightQueueWait(queueWaitNs);
        boolean completedLight = false;
        try {
            try {
                markFeatureActive(holder, true);
            } catch (Throwable assertErr) {
                holder.resetLightScheduled();
                throw assertErr;
            }
            holder.setLightRunning(true);
            holder.setLastWorkerName(Thread.currentThread().getName());
            long lightNanos = 0L;
            long flushLightNs = 0L;
            boolean entered = false;
            try {
                ThreadLocalWorldView.enter(world, pos, proto, "Light", holder.getOrderSeq());
                entered = true;
                proto.setOwnerThread(Thread.currentThread());
                ThreadLocalWorldView.attachStencil(neighbourhood);
                // Flush every cross-chunk block written into this chunk by neighbors during FEATURES
                // before computing SKY/BLOCK light and encoding SPacketChunkData.
                long tFlush = System.nanoTime();
                try {
                    proto.flushStagedBlocksBefore(world, Long.MAX_VALUE);
                } catch (Throwable t) {
                    com.cleanroommc.worldflow.debug.SilentErrorTracker.record("executeLightStage.flushStaged", t);
                }
                flushLightNs = System.nanoTime() - tFlush;
                lightNanos = runWorkerLightPass(holder, world, pos, proto);
            } catch (Throwable t) {
                com.cleanroommc.worldflow.pipeline.lighting.AlfheimThreadLocalLight.LIGHT_ERROR_COUNT.incrementAndGet();
                WorldFlow.LOGGER.debug("[WorldFlow] Decoupled light stage failed for chunk [{}, {}]", pos.x, pos.z, t);
            } finally {
                if (entered) {
                    ThreadLocalWorldView.exit();
                }
                proto.clearOwnerThread(Thread.currentThread());
                holder.setLightRunning(false);
            }
            if (holder.isAbandoned() || holder.isDone()) {
                finishFeatureAccounting(holder, proto, featureStartNanos);
                return;
            }
            if (com.cleanroommc.worldflow.debug.WorldFlowTrace.fingerprintsEnabled() && proto.getChunk() != null) {
                computeWorkerFingerprint(world, pos, holder, proto.getChunk());
            }
            if (ModConfig.CONCURRENCY == null || ModConfig.CONCURRENCY.enableAsyncChunkSend) {
                com.cleanroommc.worldflow.pipeline.net.AsyncChunkPacketBuilder.buildIfRequested(holder, world, proto.getChunk());
            }
            if (lightNanos >= 50_000_000L && com.cleanroommc.worldflow.debug.WorldFlowTrace.isEnabled()) {
                WorldFlow.LOGGER.warn(String.format(java.util.Locale.ROOT,
                        "[WF-SLOW-LIGHT] dim=%d chunk=[%d, %d] light=%.1fms flush=%.1fms qWait=%.1fms complete=%b",
                        world.provider != null ? world.provider.getDimension() : 0, pos.x, pos.z,
                        lightNanos / 1_000_000.0, flushLightNs / 1_000_000.0, queueWaitNs / 1_000_000.0,
                        holder.wasLitWithCompleteNeighbours()));
            }
            com.cleanroommc.worldflow.debug.WorldFlowTrace.log("LIGHT_END", "dim", world.provider.getDimension(),
                    "x", pos.x, "z", pos.z, "orderSeq", holder.getOrderSeq(), "fullOrder", holder.getFullOrder(),
                    "lightNs", lightNanos, "queueWaitNs", queueWaitNs,
                    "completeNeighbours", holder.wasLitWithCompleteNeighbours(),
                    "lightPopulated", proto.getChunk() != null && proto.getChunk().isLightPopulated());
            trackFeaturesDoneRemoved(holder);
            holder.setCurrentStatus(ChunkStatus.LIGHT);
            holder.getWorkerDoneFuture().complete(proto.getChunk());
            finishFeatureAccounting(holder, proto, featureStartNanos);
            completedLight = true;
            completeWriter(holder);
        } finally {
            if (!completedLight) {
                // Guarantee the LIGHT LockToken and active writer entry are never leaked on any throw/early exit.
                markFeatureInactive(holder);
            }
        }
    }

    private void finishFeatureAccounting(StatusHolder holder, ProtoChunk proto, long stageStartNanos) {
        long started = stageStartNanos > 0L ? stageStartNanos : holder.getFeatureStageStartNanos();
        this.totalFeaturesNanos.addAndGet(System.nanoTime() - started);
        this.totalFeaturesCount.incrementAndGet();
        checkLogMetrics();
        holder.setFeaturesRunning(false);
        holder.setSerialPending(false);
        holder.setNextGeneratorIndex(0);
        proto.clearOwnerThread(Thread.currentThread());
    }

    private void handleFeatureFailure(StatusHolder holder, WorldServer world, ProtoChunk proto, long stageStartNanos, Throwable t) {
        com.cleanroommc.worldflow.debug.WorldFlowTrace.log("FEAT_FAIL", "x", holder.getPos().x, "z", holder.getPos().z,
                "orderSeq", holder.getOrderSeq(), "fullOrder", holder.getFullOrder(),
                "stage", holder.getCurrentStatus(), "err", t);
        markFeatureInactive(holder);
        if (holder.isAbandoned()) {
            finishFeatureAccounting(holder, proto, stageStartNanos);
            return;
        }
        if (holder.markMainThreadRetry()) {
            WorldFlow.LOGGER.warn("[WorldFlow] Off-thread error decorating chunk [{}, {}], regenerating it fully on the main thread",
                    holder.getPos().x, holder.getPos().z, t);
            finishFeatureAccounting(holder, proto, stageStartNanos);
            retryFeaturesOnMainThread(holder);
        } else {
            finishFeatureAccounting(holder, proto, stageStartNanos);
            failHolder(holder, t);
        }
    }

    private void retryBaseGenOnMainThread(StatusHolder holder) {
        com.cleanroommc.worldflow.debug.WorldFlowTrace.log("RETRY_BASE_MAIN", "x", holder.getPos().x, "z", holder.getPos().z,
                "orderSeq", holder.getOrderSeq(), "fullOrder", holder.getFullOrder());
        WorldServer world = holder.getWorld();
        ChunkPos pos = holder.getPos();
        Runnable action = () -> {
            if (holder.isDone()) {
                return;
            }
            try {
                executeBaseGeneration(holder, false);
            } catch (Throwable t) {
                WorldFlow.LOGGER.error("[WorldFlow] Main-thread base generation retry failed for chunk [{}, {}]", pos.x, pos.z, t);
                fallbackToMainThreadSerial(holder);
            }
        };
        if (world.isCallingFromMinecraftThread()) {
            action.run();
        } else {
            world.addScheduledTask(action);
        }
    }

    private void retryFeaturesOnMainThread(StatusHolder holder) {
        com.cleanroommc.worldflow.debug.WorldFlowTrace.log("RETRY_FEAT_MAIN", "x", holder.getPos().x, "z", holder.getPos().z,
                "orderSeq", holder.getOrderSeq(), "fullOrder", holder.getFullOrder());
        WorldServer world = holder.getWorld();
        ChunkPos pos = holder.getPos();
        Runnable action = () -> {
            if (holder.isDone() || holder.isAbandoned()) {
                holder.releaseRegionLockToken();
                return;
            }
            try {
                // Acquire non-blocking region lock before main-thread retry so we never overlap
                // an active parallel worker writing a neighboring chunk in the 3x3 stencil.
                boolean useRegionLock = ModConfig.CONCURRENCY == null || ModConfig.CONCURRENCY.enableRegionLocking;
                if (useRegionLock && holder.getRegionLockToken() == null) {
                    AsyncRegionLock.LockToken token = AsyncRegionLock.forDim(holder.getDimension()).tryAcquireImmediate(pos.x, pos.z, getRegionLockRadius());
                    if (token == null) {
                        // Retry off the immediate main-tick queue to avoid same-tick busy spinning.
                        GenerationWorkerPool.getInstance().executeWorker(() -> retryFeaturesOnMainThread(holder));
                        return;
                    }
                    holder.setRegionLockToken(token);
                    if (holder.isDone() || holder.isAbandoned()) {
                        holder.releaseRegionLockToken();
                        return;
                    }
                }
                ProtoChunk proto = holder.getProtoChunk();
                proto.resetForRegeneration();
                ProtoChunk[] neighbourhood = holder.getFeatureNeighbourhood();
                if (neighbourhood == null) {
                    neighbourhood = new ProtoChunk[9];
                }
                neighbourhood[4] = proto;
                // Base terrain must be rebuilt too: the off-thread attempt may have left
                // partially modified blocks behind.
                executeBaseGeneration(holder, false);
                executeFeatures(holder, neighbourhood);
            } catch (Throwable t) {
                holder.releaseRegionLockToken();
                failHolder(holder, t);
            }
        };
        if (world.isCallingFromMinecraftThread()) {
            action.run();
        } else {
            world.addScheduledTask(action);
        }
    }

    /**
     * Terminal state for a chunk that could not be generated completely. The old code
     * published whatever primer existed (often an empty chunk), which silently corrupted
     * the world. Failing the futures makes the caller/pipeline stop loudly instead.
     */
    private void failHolder(StatusHolder holder, Throwable cause) {
        com.cleanroommc.worldflow.debug.WorldFlowTrace.log("HOLDER_FAIL", "x", holder.getPos().x, "z", holder.getPos().z,
                "orderSeq", holder.getOrderSeq(), "fullOrder", holder.getFullOrder(), "cause", cause);
        markFeatureInactive(holder);
        cancelPlanIfUnplanned(holder);
        ChunkPos pos = holder.getPos();
        WorldFlow.LOGGER.error("[WorldFlow] Chunk [{}, {}] could not be fully generated; refusing to publish a partial chunk",
                pos.x, pos.z, cause);
        holder.getFuture().completeExceptionally(cause);
        holder.getCarversFuture().completeExceptionally(cause);
        holder.getWorkerDoneFuture().completeExceptionally(cause);
        notifyPhaseDependents(holder);
        removeInFlight(holder.getDimChunkKey());
        notifyNeighboursOfCompletion(holder.getWorld(), pos.x, pos.z);
    }

    private void completeFromExistingChunk(StatusHolder holder, Chunk chunk, boolean publish) {
        com.cleanroommc.worldflow.debug.WorldFlowTrace.log("HOLDER_EXISTING", "x", holder.getPos().x, "z", holder.getPos().z,
                "orderSeq", holder.getOrderSeq(), "fullOrder", holder.getFullOrder(), "publish", publish);
        markFeatureInactive(holder);
        cancelPlanIfUnplanned(holder);
        holder.setCurrentStatus(ChunkStatus.FULL);
        holder.setOwnDecorationDone(true);
        notifyPhaseDependents(holder);
        holder.getCarversFuture().complete(chunk);
        holder.getWorkerDoneFuture().complete(chunk);
        holder.getFuture().complete(chunk);
        if (publish) {
            PublishManager.INSTANCE.publishChunk(holder.getWorld(), holder);
        }
        removeInFlight(holder.getDimChunkKey());
        notifyNeighboursOfCompletion(holder.getWorld(), holder.getPos().x, holder.getPos().z);
        drainDeferredRegionLocks();
    }

    private void fallbackToMainThreadSerial(StatusHolder holder) {
        com.cleanroommc.worldflow.debug.WorldFlowTrace.log("FALLBACK_MAIN", "x", holder.getPos().x, "z", holder.getPos().z,
                "orderSeq", holder.getOrderSeq(), "fullOrder", holder.getFullOrder());
        WorldServer world = holder.getWorld();
        ChunkPos pos = holder.getPos();
        Runnable action = () -> {
            try {
                if (holder.isDone()) {
                    return;
                }
                // A complete chunk already exists in memory or on disk: use it as-is.
                Chunk loaded = worldflow$loadedChunk(world, pos.x, pos.z);
                if (loaded != null) {
                    completeFromExistingChunk(holder, loaded, false);
                    return;
                }
                if (world.getChunkProvider().chunkLoader != null
                        && world.getChunkProvider().chunkLoader.isChunkGeneratedAt(pos.x, pos.z)) {
                    Chunk diskChunk = world.getChunkProvider().loadChunk(pos.x, pos.z);
                    if (diskChunk != null) {
                        holder.getProtoChunk().setUnderlyingChunk(diskChunk);
                        completeFromExistingChunk(holder, diskChunk, true);
                        return;
                    }
                }
                // Nothing usable exists: regenerate the chunk completely on this thread.
                retryFeaturesOnMainThread(holder);
            } catch (Throwable fallbackErr) {
                failHolder(holder, fallbackErr);
            }
        };

        if (world.isCallingFromMinecraftThread()) {
            action.run();
        } else {
            world.addScheduledTask(action);
        }
    }

    public final java.util.concurrent.atomic.AtomicLong totalOtgPopulateNanos = new java.util.concurrent.atomic.AtomicLong();
    public final java.util.concurrent.atomic.AtomicLong otgPopulateCount = new java.util.concurrent.atomic.AtomicLong();
    public final java.util.concurrent.atomic.AtomicLong totalForgeGenNanos = new java.util.concurrent.atomic.AtomicLong();
    public final java.util.concurrent.atomic.AtomicLong forgeGenCount = new java.util.concurrent.atomic.AtomicLong();

    public final java.util.concurrent.atomic.AtomicLong generatorLockWaitNanos = new java.util.concurrent.atomic.AtomicLong();
    public final java.util.concurrent.atomic.AtomicLong generatorLockWaits = new java.util.concurrent.atomic.AtomicLong();

    private final java.util.Map<String, java.util.concurrent.atomic.AtomicLong> genNanos = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<String, java.util.concurrent.atomic.AtomicLong> genCalls = new java.util.concurrent.ConcurrentHashMap<>();

    private void recordGeneratorTime(String name, long nanos) {
        this.genNanos.computeIfAbsent(name, k -> new java.util.concurrent.atomic.AtomicLong()).addAndGet(nanos);
        this.genCalls.computeIfAbsent(name, k -> new java.util.concurrent.atomic.AtomicLong()).incrementAndGet();
    }

    public String getTopModGenSnapshot(int limit) {
        if (this.genCalls.isEmpty()) {
            return "none";
        }
        java.util.ArrayList<java.util.Map.Entry<String, java.util.concurrent.atomic.AtomicLong>> list =
                new java.util.ArrayList<>(this.genNanos.entrySet());
        list.sort((a, b) -> Long.compare(b.getValue().get(), a.getValue().get()));
        StringBuilder sb = new StringBuilder();
        int lim = Math.min(limit, list.size());
        for (int i = 0; i < lim; i++) {
            if (i > 0) sb.append(" | ");
            String name = list.get(i).getKey();
            long nanos = list.get(i).getValue().get();
            java.util.concurrent.atomic.AtomicLong cObj = this.genCalls.get(name);
            long calls = cObj != null ? cObj.get() : 0L;
            double totalMs = nanos / 1_000_000.0;
            double avgMs = calls > 0 ? totalMs / calls : 0.0;
            sb.append(name).append('(').append(calls).append(',').append(String.format(java.util.Locale.ROOT, "%.1fms/%.2fms", totalMs, avgMs)).append(')');
        }
        return sb.toString();
    }

    private static volatile List<IWorldGenerator> cachedSortedGenerators;

    private static List<IWorldGenerator> resolveSortedGenerators() {
        List<IWorldGenerator> list = cachedSortedGenerators;
        if (list != null) {
            return list;
        }
        try {
            java.lang.reflect.Field field = GameRegistry.class.getDeclaredField("sortedGeneratorList");
            field.setAccessible(true);
            @SuppressWarnings("unchecked")
            List<IWorldGenerator> resolved = (List<IWorldGenerator>) field.get(null);
            if (resolved == null) {
                java.lang.reflect.Method m = GameRegistry.class.getDeclaredMethod("computeSortedGeneratorList");
                m.setAccessible(true);
                m.invoke(null);
                resolved = (List<IWorldGenerator>) field.get(null);
            }
            cachedSortedGenerators = list = resolved;
            if (list != null) {
                for (int i = 0; i < list.size(); i++) {
                    IWorldGenerator g = list.get(i);
                    if (g == null) continue;
                    GeneratorSafetyLevel lvl = CompatRegistry.INSTANCE.getSafetyLevel(g);
                    com.cleanroommc.worldflow.debug.WorldFlowTrace.log("SORTED_GENERATOR", "index", i,
                            "class", g.getClass().getName(), "safety", lvl);
                }
            }
            return list;
        } catch (Throwable t) {
            return null;
        }
    }

    private void runWatchdogCheck() {
        long published = PublishManager.INSTANCE.totalChunksPublished.get();
        long now = System.currentTimeMillis();

        // Diagnostic + rare last-resort self-heal. Normal completion wakes publish through
        // completeWriter()/PublishManager queues; do not scan/enqueue every second.
        if (published > this.watchdogLastPublished.get()) {
            this.watchdogLastPublished.set(published);
            this.watchdogLastProgressTime.set(now);
            this.watchdogTriggered.set(false);
        }

        // 1. Drive every in-flight chunk forward. A chunk must never sit in a non-terminal
        //    stage without a task queued: this is the single guarantee that removes orphans.
        for (StatusHolder h : this.inFlight.values()) {
            if (h == null || h.isDone()) {
                continue;
            }
            try {
                pump(h);
            } catch (Throwable t) {
                WorldFlow.LOGGER.warn("[WorldFlow] Watchdog failed to advance chunk [{}, {}]", h.getPos().x, h.getPos().z, t);
            }

        }

        // 2. Under-utilized or idle pool with pending work: promote queued requests immediately.
        if (activeFullInFlightCount() < minProgressFloor() && !this.pendingRequests.isEmpty()) {
            drainPendingRequests();
        }

        // 3. Periodic JVM deadlock check (30s interval, zero hot-path overhead).
        com.cleanroommc.worldflow.debug.DeadlockAndStallDetector.periodicCheck();

        // 4. Diagnose only a real stall (no publish for 5s), and only once per stall window.
        long stallDuration = now - this.watchdogLastProgressTime.get();
        if (stallDuration >= 5000L && !this.inFlight.isEmpty() && this.watchdogTriggered.compareAndSet(false, true)) {
            int activeWorkers = GenerationWorkerPool.getInstance().getActiveWorkerCount();
            int queueSize = GenerationWorkerPool.getInstance().getQueueSize();
            com.cleanroommc.worldflow.debug.DeadlockAndStallDetector.onStallDetected(stallDuration, activeWorkers, queueSize);
            for (StatusHolder h : this.inFlight.values()) {
                long ageMs = (System.nanoTime() - h.getSubmissionTimeNanos()) / 1_000_000L;
                if (ageMs > 5000L && !h.isDone()) {
                    long ownDoneAgeMs = h.getOwnDecorationDoneNanos() > 0L
                            ? (System.nanoTime() - h.getOwnDecorationDoneNanos()) / 1_000_000L : -1L;
                    com.cleanroommc.worldflow.debug.WorldFlowTrace.log("STALL_DETECTED", "x", h.getPos().x, "z", h.getPos().z,
                            "ageMs", ageMs, "ownDoneAgeMs", ownDoneAgeMs, "stage", h.getCurrentStatus(), "worker", h.getLastWorkerName(),
                            "ownDone", h.isOwnDecorationDone(), "workerDone", h.isWorkerDone(),
                            "carversDone", h.getCarversFuture().isDone(), "featuresScheduled", h.isFeaturesScheduled(),
                            "pubEnq", h.isPublishEnqueued(), "canPub", canPublish(h), "deferLock", h.isDeferredRegionLock());
                    WorldFlow.LOGGER.warn(String.format(
                            "[WorldFlow StallDetector] Stuck chunk [%d,%d] stage=%s worker=%s ownDone=%b ownDoneAgeMs=%d pubEnq=%b canPub=%b deferLock=%b pendingWriters=%d futureDone=%b (workerDone=%b, carversDone=%b, featScheduled=%b) active=%d queue=%d owed by: %s",
                            h.getPos().x, h.getPos().z, h.getCurrentStatus(), h.getLastWorkerName(),
                            h.isOwnDecorationDone(), ownDoneAgeMs, h.isPublishEnqueued(), canPublish(h), h.isDeferredRegionLock(),
                            h.getPendingWriters(), h.getFuture().isDone(),
                            h.isWorkerDone(), h.getCarversFuture().isDone(), h.isFeaturesScheduled(),
                            activeWorkers, queueSize, getOwedBy(h)
                    ));
                }
            }
        }
    }

    public void invalidateCarverCache(int dim, long key) {
        this.retainedProtos.remove(DimChunkKey.of(dim, key));
    }

    public java.util.Collection<StatusHolder> getInFlightSnapshot() {
        return new ArrayList<>(this.inFlight.values());
    }

    public void checkLogMetrics() {
        long now = System.currentTimeMillis();
        long last = this.lastMetricsLog.get();
        if (now - last > 30000L && this.lastMetricsLog.compareAndSet(last, now)) {
            logMetricsNow();
        }
    }

    public void forceLogMetrics() {
        this.lastMetricsLog.set(System.currentTimeMillis());
        logMetricsNow();
    }

    private void logMetricsNow() {
        if (!com.cleanroommc.worldflow.debug.WorldFlowTrace.isEnabled()) {
            return;
        }
        long now = System.currentTimeMillis();
        long totalPublished = PublishManager.INSTANCE.totalChunksPublished.get();
        long baseCount = this.totalBaseGenCount.get();
        long featCount = this.totalFeaturesCount.get();
        long pipeCount = this.totalChunksPipeline.get();
        long inlineCount = this.totalChunksInline.get();
        long totalGen = totalPublished + inlineCount;

        if (totalPublished == 0 && baseCount == 0 && featCount == 0 && pipeCount == 0 && inlineCount == 0 && this.inFlight.isEmpty()) {
            return;
        }

        long winStart = this.windowStartTimeMs.get();
        long startGen = this.windowStartGen.get();
        double chunksPerSec = 0.0;
        if (winStart > 0) {
            long elapsedMs = now - winStart;
            long deltaGen = totalGen - startGen;
            if (elapsedMs >= 500 && deltaGen >= 0) {
                chunksPerSec = (deltaGen * 1000.0) / elapsedMs;
            }
        }

        this.windowStartTimeMs.set(now);
        this.windowStartGen.set(totalGen);

        double chunksPerMin = chunksPerSec * 60.0;
        double avgBaseMs = baseCount > 0 ? (this.totalBaseGenNanos.get() / 1_000_000.0) / baseCount : 0.0;
        double avgFeatMs = featCount > 0 ? (this.totalFeaturesNanos.get() / 1_000_000.0) / featCount : 0.0;
        int queueDepth = PublishManager.INSTANCE.getPendingCount();
        long otgN = this.otgPopulateCount.get();
        long forgeN = this.forgeGenCount.get();
        long lightN = PublishManager.INSTANCE.totalLightCount.get();
        double avgOtgMs = otgN > 0 ? (this.totalOtgPopulateNanos.get() / 1_000_000.0) / otgN : 0.0;
        double avgForgeMs = forgeN > 0 ? (this.totalForgeGenNanos.get() / 1_000_000.0) / forgeN : 0.0;
        double avgLightMs = lightN > 0 ? (PublishManager.INSTANCE.totalLightNanos.get() / 1_000_000.0) / lightN : 0.0;
        long plotN = com.cleanroommc.worldflow.pipeline.otg.OTGStructureService.CALL_COUNT.get();
        double avgPlotWorkMs = plotN > 0 ? (com.cleanroommc.worldflow.pipeline.otg.OTGStructureService.TOTAL_WORK_NANOS.get() / 1_000_000.0) / plotN : 0.0;
        double avgPlotWaitMs = plotN > 0 ? (com.cleanroommc.worldflow.pipeline.otg.OTGStructureService.TOTAL_WAIT_NANOS.get() / 1_000_000.0) / plotN : 0.0;
        long pubN = PublishManager.INSTANCE.publishCount.get();
        long pubDiv = Math.max(1, pubN);
        double pubIns = PublishManager.INSTANCE.nanosInsert.get() / 1_000_000.0 / pubDiv;
        double pubFlush = PublishManager.INSTANCE.nanosFlush.get() / 1_000_000.0 / pubDiv;
        double pubSan = PublishManager.INSTANCE.nanosSanitize.get() / 1_000_000.0 / pubDiv;
        double pubLoad = PublishManager.INSTANCE.nanosOnLoad.get() / 1_000_000.0 / pubDiv;
        double pubEv = PublishManager.INSTANCE.nanosEvents.get() / 1_000_000.0 / pubDiv;
        double pubPl = PublishManager.INSTANCE.nanosPlayer.get() / 1_000_000.0 / pubDiv;
        double otgBefore = com.cleanroommc.worldflow.pipeline.otg.OTGPhaseProfiler.avgMs(0);
        double otgBo4 = com.cleanroommc.worldflow.pipeline.otg.OTGPhaseProfiler.avgMs(1);
        double otgAfter = com.cleanroommc.worldflow.pipeline.otg.OTGPhaseProfiler.avgMs(2);
        double otgStruct = com.cleanroommc.worldflow.pipeline.otg.OTGPhaseProfiler.avgMs(3);
        double otgBio = com.cleanroommc.worldflow.pipeline.otg.OTGPhaseProfiler.avgMs(4);
        long lockWaits = this.generatorLockWaits.get();
        double avgGenLockWaitMs = lockWaits > 0 ? (this.generatorLockWaitNanos.get() / 1_000_000.0) / lockWaits : 0.0;

        if (!this.genCalls.isEmpty() && (now % 5 == 0)) {
            this.genCalls.entrySet().stream()
                    .sorted((a, b) -> Long.compare(b.getValue().get(), a.getValue().get()))
                    .limit(5)
                    .forEach(e -> {
                        long calls = e.getValue().get();
                        long nanos = this.genNanos.getOrDefault(e.getKey(), new java.util.concurrent.atomic.AtomicLong()).get();
                        WorldFlow.LOGGER.info("[WorldFlow GenProf] {} calls={} avg={}ms", e.getKey(), calls, calls > 0 ? nanos / 1_000_000L / calls : 0);
                    });
        }

        WorldFlow.LOGGER.info("[WorldFlow ResProf] {}", com.cleanroommc.worldflow.pipeline.otg.OTGPhaseProfiler.topResources(5));
        WorldFlow.LOGGER.info("[WorldFlow OTGProf] BO4Plot=[{}] TreeGen=[{}] FlatLight=[c={} n={} s={} bEx={} resend={} preSend={}]",
                safeStaticMetrics("com.pg85.otg.customobjects.structures.bo4.CustomStructurePlotter", "snapshotMetrics"),
                safeStaticMetrics("com.pg85.otg.generator.resource.TreeGen", "snapshotTreeMetrics"),
                com.cleanroommc.worldflow.pipeline.lighting.FlatLightPropagator.PROPAGATED_CHUNKS.get(),
                com.cleanroommc.worldflow.pipeline.lighting.FlatLightPropagator.PROPAGATED_NODES.get(),
                com.cleanroommc.worldflow.pipeline.lighting.FlatLightPropagator.SECTION_NOTIFIES.get(),
                com.cleanroommc.worldflow.pipeline.lighting.FlatLightPropagator.BUDGET_EXHAUSTED.get(),
                PublishManager.INSTANCE.lightResendPackets.get(),
                PublishManager.INSTANCE.preSendLightApplied.get());
        WorldFlow.LOGGER.info("[WorldFlow Perf] {} {} dtDrop={}",
                com.cleanroommc.worldflow.debug.DtForensics.snapshot(),
                PublishManager.INSTANCE.snapshotPaceMetrics(),
                com.cleanroommc.worldflow.debug.WorldFlowTrace.DT_DROPPED.get());
        WorldFlow.LOGGER.info("[WorldFlow Verify] {}",
                com.cleanroommc.worldflow.debug.ModVerificationReport.compactSummary(false));
        com.cleanroommc.worldflow.debug.ModVerificationReport.writeReport(
                com.cleanroommc.worldflow.debug.WorldFlowTrace.getTraceDir(), false);

        WorldFlow.LOGGER.info("[WorldFlow Counts] base={} features={} published={} inflight={}",
                this.totalBaseGenCount.get(), this.totalFeaturesCount.get(),
                PublishManager.INSTANCE.totalChunksPublished.get(), this.inFlight.size());

        WorldFlow.LOGGER.info("[WorldFlow Pool] active base={} feat={} queue base={} feat={} workers base={} feat={}",
                GenerationWorkerPool.getInstance().getBaseGenActiveCount(),
                GenerationWorkerPool.getInstance().getFeaturesActiveCount(),
                GenerationWorkerPool.getInstance().getBaseGenQueueSize(),
                GenerationWorkerPool.getInstance().getFeaturesQueueSize(),
                GenerationWorkerPool.getInstance().getBaseGenWorkerCount(),
                GenerationWorkerPool.getInstance().getFeaturesWorkerCount());

        {
            GenerationWorkerPool.StealingPool sp = GenerationWorkerPool.getInstance().getStealingPool();
            PublishManager pm = PublishManager.INSTANCE;
            AsyncRegionLock.MetricsSnapshot rl = AsyncRegionLock.aggregateMetrics();
            long lp = com.cleanroommc.worldflow.pipeline.lighting.AlfheimThreadLocalLight.LIGHT_PASS_COUNT.get();
            long dc = pm.diskCheckCount.get();
            long pt = pm.pubTickCount.get();
            long pkb = com.cleanroommc.worldflow.pipeline.net.AsyncChunkPacketBuilder.BUILT_COUNT.get();
            WorldFlow.LOGGER.info(String.format(java.util.Locale.ROOT,
                    "[WorldFlow Diag] Light: pass=%d avg=%.2fms max=%.2fms pop=%d/%d fbMain=%d err=%d pktSkip=%d onLoadSkip=%d qMax=%d qwMax=%.2fms lwMax=%.2fms extD=%d | Pool: shards=%d local=%d steal=%d park=%d wake=%d waitMax=%.2fms wakeContend=%.2fms q=%s | RLock: acq=%d imm=%d cont=%d tok=%d slots=%d waitMax=%.2fms holdAvg=%.2fms holdMax=%.2fms | BaseHalo=%d | BN: n=%d avg=%.2fms lockW=%.1fms | SerialFB=%d | Pkt: built=%d sent=%d fail=%d fbNull=%d fbLate=%d avg=%.2fms | DiskChk: n=%d avg=%.3fms max=%.2fms | PubTick: avg=%.2fms max=%.2fms maxPub=%.2fms maxPkt=%d lateStg=%d teOrph=%d teHyg=%.2fms/%d (loaded=%d) traceDrop=%d/%d",
                    lp,
                    lp > 0 ? com.cleanroommc.worldflow.pipeline.lighting.AlfheimThreadLocalLight.LIGHT_PASS_NANOS.get() / 1_000_000.0 / lp : 0.0,
                    com.cleanroommc.worldflow.pipeline.lighting.AlfheimThreadLocalLight.LIGHT_MAX_PASS_NANOS.get() / 1_000_000.0,
                    com.cleanroommc.worldflow.pipeline.lighting.AlfheimThreadLocalLight.LIGHT_POPULATED_TRUE.get(),
                    com.cleanroommc.worldflow.pipeline.lighting.AlfheimThreadLocalLight.LIGHT_POPULATED_FALSE.get(),
                    com.cleanroommc.worldflow.pipeline.lighting.AlfheimThreadLocalLight.LIGHT_FALLBACK_MAIN.get(),
                    com.cleanroommc.worldflow.pipeline.lighting.AlfheimThreadLocalLight.LIGHT_ERROR_COUNT.get(),
                    com.cleanroommc.worldflow.pipeline.lighting.AlfheimThreadLocalLight.LIGHT_PACKET_SKIP_COUNT.get(),
                    com.cleanroommc.worldflow.pipeline.lighting.AlfheimThreadLocalLight.LIGHT_ONLOAD_SKIP_COUNT.get(),
                    com.cleanroommc.worldflow.pipeline.lighting.AlfheimThreadLocalLight.LIGHT_QUEUE_MAX_LEN.get(),
                    com.cleanroommc.worldflow.pipeline.lighting.AlfheimThreadLocalLight.LIGHT_MAX_QUEUE_WAIT_NANOS.get() / 1_000_000.0,
                    com.cleanroommc.worldflow.pipeline.lighting.AlfheimThreadLocalLight.LIGHT_MAX_LOCK_WAIT_NANOS.get() / 1_000_000.0,
                    com.cleanroommc.worldflow.pipeline.lighting.AlfheimThreadLocalLight.LIGHT_EXT_DELTAS_QUEUED.get(),
                    sp != null ? sp.getShardCount() : 0,
                    sp != null ? sp.localPopCount.sum() : 0,
                    sp != null ? sp.stealCount.sum() : 0,
                    sp != null ? sp.parkCount.get() : 0,
                    sp != null ? sp.wakeCount.get() : 0,
                    sp != null ? sp.maxTaskWaitNanos.get() / 1_000_000.0 : 0.0,
                    sp != null ? sp.wakeLockContendNanos.get() / 1_000_000.0 : 0.0,
                    sp != null ? sp.getShardQueueSummary() : "[]",
                    rl.totalAcquires, rl.immediateAcquires, rl.contendedAcquires,
                    rl.activeTokens, rl.activeSlots, rl.maxWaitNanos / 1_000_000.0,
                    rl.totalReleases > 0 ? rl.totalHoldNanos / 1_000_000.0 / rl.totalReleases : 0.0,
                    rl.maxHoldNanos / 1_000_000.0,
                    Math.max(0L, this.totalBaseGenCount.get() - this.totalFeaturesCount.get()),
                    com.cleanroommc.worldflow.pipeline.compat.BetterNetherMetrics.BN_CALLS.get(),
                    com.cleanroommc.worldflow.pipeline.compat.BetterNetherMetrics.BN_CALLS.get() > 0
                            ? com.cleanroommc.worldflow.pipeline.compat.BetterNetherMetrics.BN_NANOS.get() / 1_000_000.0
                            / com.cleanroommc.worldflow.pipeline.compat.BetterNetherMetrics.BN_CALLS.get() : 0.0,
                    com.cleanroommc.worldflow.pipeline.compat.BetterNetherMetrics.BN_LOCK_WAIT_NANOS.get() / 1_000_000.0,
                    StageExecutors.INSTANCE.serialFallbackTasks.get(),
                    pkb, com.cleanroommc.worldflow.pipeline.net.AsyncChunkPacketBuilder.SENT_COUNT.get(),
                    com.cleanroommc.worldflow.pipeline.net.AsyncChunkPacketBuilder.FAILED_COUNT.get(),
                    com.cleanroommc.worldflow.pipeline.net.AsyncChunkPacketBuilder.FALLBACK_NULL_COUNT.get(),
                    com.cleanroommc.worldflow.pipeline.net.AsyncChunkPacketBuilder.FALLBACK_LATE_STAGED_COUNT.get(),
                    pkb > 0 ? com.cleanroommc.worldflow.pipeline.net.AsyncChunkPacketBuilder.TOTAL_BUILD_NANOS.get() / 1_000_000.0 / pkb : 0.0,
                    dc, dc > 0 ? pm.diskCheckNanos.get() / 1_000_000.0 / dc : 0.0, pm.diskCheckMaxNanos.get() / 1_000_000.0,
                    pt > 0 ? pm.pubTickNanos.get() / 1_000_000.0 / pt : 0.0,
                    pm.pubTickMaxNanos.get() / 1_000_000.0, pm.maxPubNanos.get() / 1_000_000.0,
                    pm.maxPacketsPerTick.get(), pm.lateStagedTotal.get(), pm.teOrphanRemoved.get(),
                    pm.teHygieneScanNanos.get() / 1_000_000.0, pm.teHygieneRemoved.get(), pm.lastLoadedTeCount,
                    com.cleanroommc.worldflow.debug.WorldFlowTrace.TRACE_DROPPED.get(),
                    com.cleanroommc.worldflow.debug.WorldFlowTrace.FP_DROPPED.get()
            ));
            String plotSnap = "n/a";
            String objSnap = "n/a";
            try {
                plotSnap = (String) Class.forName("com.pg85.otg.customobjects.structures.bo4.CustomStructurePlotter")
                        .getMethod("snapshotMetrics").invoke(null);
            } catch (Throwable ignored) {}
            try {
                objSnap = (String) Class.forName("com.pg85.otg.customobjects.CustomObjectCollection")
                        .getMethod("snapshotMetrics").invoke(null);
            } catch (Throwable ignored) {}
            double doPopMs = com.cleanroommc.worldflow.pipeline.otg.OTGPhaseProfiler.avgMs(4);
            double r0Ms = com.cleanroommc.worldflow.pipeline.otg.OTGPhaseProfiler.avgMs(0);
            double b1Ms = com.cleanroommc.worldflow.pipeline.otg.OTGPhaseProfiler.avgMs(1);
            double r2Ms = com.cleanroommc.worldflow.pipeline.otg.OTGPhaseProfiler.avgMs(2);
            double s3Ms = com.cleanroommc.worldflow.pipeline.otg.OTGPhaseProfiler.avgMs(3);
            double p5Ms = com.cleanroommc.worldflow.pipeline.otg.OTGPhaseProfiler.avgMs(5);
            double e6Ms = com.cleanroommc.worldflow.pipeline.otg.OTGPhaseProfiler.avgMs(6);
            double otherMs = Math.max(0.0, doPopMs - r0Ms - b1Ms - r2Ms - s3Ms - p5Ms - e6Ms);
            WorldFlow.LOGGER.info(String.format(java.util.Locale.ROOT,
                    "[WorldFlow OTG] doPop=%.1fms (res1=%.1f bo4=%.1f res2=%.1f defStr=%.1f plotBo4=%.1f popEv=%.1f other=%.1f) | Plot: %s | Obj: %s | TopRes: %s",
                    doPopMs, r0Ms, b1Ms, r2Ms, s3Ms, p5Ms, e6Ms, otherMs, plotSnap, objSnap,
                    com.cleanroommc.worldflow.pipeline.otg.OTGPhaseProfiler.topResources(5)));
        }

        WorldFlow.LOGGER.info(String.format(
                "[WorldFlow Metrics] Rate: %.1f chunks/s (%.0f chunks/min) | Published: %d | path=pipeline:%d / path=inline:%d | Queue Depth: %d | In-Flight: %d | Avg BaseGen: %.1fms | Avg Features: %.1fms | OTG: %.1fms | ForgeGen: %.1fms | Light: %.1fms | Plot: %.1fms (wait %.1fms) | GenLockWait: %.1fms | Pub: flush %.1f load %.1f ev %.1f | OTG: res %.1f bo4 %.1f res2 %.1f struct %.1f bio %.1f | Serialized: %d | Parallel: %d | Guards blocked: %d | Workers: base=%d feat=%d (auto)",
                chunksPerSec,
                chunksPerMin,
                totalPublished,
                pipeCount,
                inlineCount,
                queueDepth,
                this.inFlight.size(),
                avgBaseMs,
                avgFeatMs,
                avgOtgMs,
                avgForgeMs,
                avgLightMs,
                avgPlotWorkMs,
                avgPlotWaitMs,
                avgGenLockWaitMs,
                pubFlush, pubLoad, pubEv,
                otgBefore, otgBo4, otgAfter, otgStruct, otgBio,
                this.serializedCount.get(),
                this.parallelCount.get(),
                this.guardsBlockedCount.get(),
                GenerationWorkerPool.getInstance().getBaseGenWorkerCount(),
                GenerationWorkerPool.getInstance().getFeaturesWorkerCount()
        ));
        if (com.cleanroommc.worldflow.debug.WorldFlowTrace.isEnabled()) {
            com.cleanroommc.worldflow.debug.WorldFlowTrace.log("SCHED_METRICS",
                    "chunksPerSec", String.format(java.util.Locale.ROOT, "%.3f", chunksPerSec),
                    "published", totalPublished, "pipeline", pipeCount, "inline", inlineCount,
                    "queueDepth", queueDepth, "inFlight", this.inFlight.size(),
                    "avgBaseMs", String.format(java.util.Locale.ROOT, "%.3f", avgBaseMs),
                    "avgFeatMs", String.format(java.util.Locale.ROOT, "%.3f", avgFeatMs),
                    "avgOtgMs", String.format(java.util.Locale.ROOT, "%.3f", avgOtgMs),
                    "avgForgeMs", String.format(java.util.Locale.ROOT, "%.3f", avgForgeMs),
                    "avgLightMs", String.format(java.util.Locale.ROOT, "%.3f", avgLightMs),
                    "avgPlotWorkMs", String.format(java.util.Locale.ROOT, "%.3f", avgPlotWorkMs),
                    "avgPlotWaitMs", String.format(java.util.Locale.ROOT, "%.6f", avgPlotWaitMs),
                    "avgGenLockWaitMs", String.format(java.util.Locale.ROOT, "%.6f", avgGenLockWaitMs),
                    "serialized", this.serializedCount.get(), "parallel", this.parallelCount.get(),
                    "guardsBlocked", this.guardsBlockedCount.get(),
                    "baseNanos", this.totalBaseGenNanos.get(), "featNanos", this.totalFeaturesNanos.get(),
                    "otgNanos", this.totalOtgPopulateNanos.get(), "forgeNanos", this.totalForgeGenNanos.get(),
                    "lightNanos", PublishManager.INSTANCE.totalLightNanos.get(),
                    "stagedBlocks", com.cleanroommc.worldflow.cascade.staging.CascadeBlockBuffer.INSTANCE.getCurrentlyStagedCount());
        }
    }

    @Nullable
    public Chunk awaitOrGenerateSync(WorldServer world, int x, int z, long timeoutMs) {
        // 1. Check live loaded chunks
        Chunk loaded = worldflow$loadedChunk(world, x, z);
        if (loaded != null) {
            return loaded;
        }

        // 2. DISK-EXISTENCE GUARD: Check if chunk is saved on disk — NEVER overwrite existing world data!
        if (world.getChunkProvider().chunkLoader != null && world.getChunkProvider().chunkLoader.isChunkGeneratedAt(x, z)) {
            if (world.isCallingFromMinecraftThread()) {
                Chunk diskChunk = world.getChunkProvider().loadChunk(x, z);
                if (diskChunk != null) {
                    return diskChunk;
                }
            } else {
                // Never mutate ChunkProviderServer state off the server thread.
                return worldflow$loadedChunk(world, x, z);
            }
        }

        // 3. Check if chunk is already in flight in the parallel pipeline
        int dim = DimChunkKey.dimOf(world);
        DimChunkKey key = DimChunkKey.of(dim, x, z);
        StatusHolder holder = this.inFlight.get(key);
        boolean isServerThread = world.getMinecraftServer() != null && world.getMinecraftServer().isCallingFromMinecraftThread();
        if (holder != null) {
            holder.bumpPriority(GenerationPriority.IMMEDIATE);
            if (holder.isDone()) {
                Chunk done = worldflow$loadedChunk(world, x, z);
                if (done != null) return done;
                Chunk protoChunk = holder.getProtoChunk().getChunk();
                if (protoChunk instanceof com.cleanroommc.worldflow.pipeline.IWorldFlowChunk
                        && ((com.cleanroommc.worldflow.pipeline.IWorldFlowChunk) protoChunk).worldflow$isPublished()) {
                    return protoChunk;
                }
            }
            if (holder.isWorkerDone() || holder.getCurrentStatus().isAtLeast(ChunkStatus.LIGHT)) {
                if (isServerThread) {
                    PublishManager.INSTANCE.publishChunk(world, holder);
                    Chunk published = worldflow$loadedChunk(world, x, z);
                    if (published != null) return published;
                }
            }
            if (isServerThread) {
                // Never block the server thread. Abandon and let vanilla load/generate synchronously.
                abandonForVanilla(key.dim, key.key, holder);
                return world.getChunkProvider().provideChunk(x, z);
            }
            try {
                Chunk result = holder.getFuture().get(timeoutMs, TimeUnit.MILLISECONDS);
                if (result != null) return result;
            } catch (Throwable ignored) {
            }
            // Never return an in-progress ProtoChunk.
            return worldflow$loadedChunk(world, x, z);
        }

        // 4. Synchronous caller fallback: take vanilla inline path
        return world.getChunkProvider().provideChunk(x, z);
    }

    @Nullable
    public StatusHolder getInFlight(int dim, long key) {
        return this.inFlight.get(DimChunkKey.of(dim, key));
    }

    @Nullable
    public StatusHolder getPendingRequest(int dim, long key) {
        return this.pendingRequests.get(DimChunkKey.of(dim, key));
    }

    @Nullable
    public ProtoChunk getProtoChunkAny(net.minecraft.world.World world, long key) {
        int dim = DimChunkKey.dimOf(world);
        DimChunkKey dKey = DimChunkKey.of(dim, key);
        StatusHolder holder = this.inFlight.get(dKey);
        if (holder != null && (world == null || holder.getWorld() == world)) {
            return holder.getProtoChunk();
        }
        ProtoChunk retained = this.retainedProtos.get(dKey);
        if (retained != null && (world == null || retained.getWorld() == world)) {
            return retained;
        }
        ProtoChunk cached = this.neighbourCache.get(dKey);
        return (cached != null && (world == null || cached.getWorld() == world)) ? cached : null;
    }

    /** Removes a holder whose contract is already satisfied (e.g. CARVERS-only neighbour). */
    public void removeInFlightQuiet(DimChunkKey key, StatusHolder expected) {
        if (this.inFlight.remove(key, expected)) {
            this.publishableSet.remove(expected);
            expected.cancelRegionLockRequest();
            markFeatureInactive(expected);
            trackInFlightRemoved(expected);
            cancelPlanIfUnplanned(expected);
            expected.getFeaturesDoneFuture().complete(expected.getProtoChunk() != null ? expected.getProtoChunk().getChunk() : null);
            notifyPhaseDependents(expected);
            notifyNeighboursFeaturesDone(expected.getWorld(), expected.getPos().x, expected.getPos().z);
            releaseProtected(expected);
            drainPendingRequests();
        }
    }

    public void removeInFlight(WorldServer world, long key, StatusHolder expected) {
        removeInFlight(DimChunkKey.of(world, key), expected);
    }

    public void removeInFlight(DimChunkKey key, StatusHolder expected) {
        if (expected == null) {
            return;
        }
        if (this.inFlight.remove(key, expected)) {
            this.publishableSet.remove(expected);
            expected.cancelRegionLockRequest();
            markFeatureInactive(expected);
            trackInFlightRemoved(expected);
            cancelPlanIfUnplanned(expected);
            expected.getFeaturesDoneFuture().complete(expected.getProtoChunk() != null ? expected.getProtoChunk().getChunk() : null);
            notifyPhaseDependents(expected);
            notifyNeighboursFeaturesDone(expected.getWorld(), expected.getPos().x, expected.getPos().z);
            releaseProtected(expected);
            drainPendingRequests();
        }
    }

    /**
     * Abandon a pipeline request that collided with a synchronous vanilla load on
     * the server thread. Callers waiting on the holder get a cancellation; running
     * workers may finish but their publish is dropped when an existing chunk is found.
     */
    public void abandonForVanilla(int dim, long key, StatusHolder holder) {
        if (holder == null) {
            return;
        }
        DimChunkKey dKey = DimChunkKey.of(dim, key);
        clearCenterReservation(holder);
        markFeatureInactive(holder);
        holder.cancelRegionLockRequest();
        holder.releaseRegionLockToken();
        cancelPlanIfUnplanned(holder);
        holder.markAbandoned();
        if (this.inFlight.remove(dKey, holder)) {
            this.publishableSet.remove(holder);
            trackInFlightRemoved(holder);
            releaseProtected(holder);
        } else {
            this.publishableSet.remove(holder);
            trackFeaturesDoneRemoved(holder);
        }
        this.pendingRequests.remove(dKey, holder);
        notifyPhaseDependents(holder);
        java.util.concurrent.CancellationException cancelled =
                new java.util.concurrent.CancellationException("Superseded by synchronous vanilla chunk load");
        holder.getCarversFuture().completeExceptionally(cancelled);
        holder.getFeaturesDoneFuture().completeExceptionally(cancelled);
        holder.getWorkerDoneFuture().completeExceptionally(cancelled);
        holder.getFuture().completeExceptionally(cancelled);
        notifyNeighboursFeaturesDone(holder.getWorld(), holder.getPos().x, holder.getPos().z);
        notifyNeighboursOfCompletion(holder.getWorld(), holder.getPos().x, holder.getPos().z);
        drainDeferredRegionLocks(dim);
    }

    public void removeInFlight(int dim, long key) {
        removeInFlight(DimChunkKey.of(dim, key));
    }

    public void removeInFlight(DimChunkKey key) {
        StatusHolder removed = this.inFlight.remove(key);
        if (removed != null) {
            this.publishableSet.remove(removed);
            removed.cancelRegionLockRequest();
            markFeatureInactive(removed);
            cancelPlanIfUnplanned(removed);
            trackInFlightRemoved(removed);
            notifyPhaseDependents(removed);
            releaseProtected(removed);
        }
        if (removed != null && !removed.isDone()) {
            // Every removal path is supposed to complete the holder's futures first.
            // If one doesn't, callers waiting on getFuture() would hang forever, so
            // complete them here as a last-resort safety net.
            Chunk fallback = removed.getProtoChunk() != null ? removed.getProtoChunk().getChunk() : null;
            WorldFlow.LOGGER.warn("[WorldFlow] removeInFlight dropped an incomplete holder [{}, {}] stage={} ownDone={} workerDone={} carversDone={}; completing futures",
                    removed.getPos().x, removed.getPos().z, removed.getCurrentStatus(),
                    removed.isOwnDecorationDone(), removed.isWorkerDone(), removed.getCarversFuture().isDone(),
                    new Throwable("removeInFlight caller"));
            removed.getCarversFuture().complete(fallback);
            removed.getFeaturesDoneFuture().complete(fallback);
            removed.getWorkerDoneFuture().complete(fallback);
            removed.getFuture().complete(fallback);
            notifyNeighboursFeaturesDone(removed.getWorld(), removed.getPos().x, removed.getPos().z);
        }
        drainPendingRequests();
    }

    /** Complete {@code dropped}'s futures with {@code driver}'s results, so no caller is orphaned. */
    private static void chainFutures(StatusHolder driver, StatusHolder dropped) {
        if (driver == null || dropped == null || driver == dropped) {
            return;
        }
        driver.getFuture().whenComplete((c, t) -> {
            if (t != null) dropped.getFuture().completeExceptionally(t);
            else dropped.getFuture().complete(c);
        });
        driver.getCarversFuture().whenComplete((c, t) -> {
            if (t != null) dropped.getCarversFuture().completeExceptionally(t);
            else dropped.getCarversFuture().complete(c);
        });
        driver.getFeaturesDoneFuture().whenComplete((c, t) -> {
            if (t != null) dropped.getFeaturesDoneFuture().completeExceptionally(t);
            else dropped.getFeaturesDoneFuture().complete(c);
        });
        driver.getWorkerDoneFuture().whenComplete((c, t) -> {
            if (t != null) dropped.getWorkerDoneFuture().completeExceptionally(t);
            else dropped.getWorkerDoneFuture().complete(c);
        });
    }

    private static boolean isInsidePlayerRange(StatusHolder holder, int extraMargin) {
        if (holder == null || holder.getWorld() == null) {
            return true;
        }
        WorldServer world = holder.getWorld();
        if (world.playerEntities.isEmpty() || world.getMinecraftServer() == null) {
            return true;
        }
        int viewDist = world.getMinecraftServer().getPlayerList() != null
                ? world.getMinecraftServer().getPlayerList().getViewDistance() : 10;
        int limit = viewDist + extraMargin;
        int limitSq = limit * limit;
        int cx = holder.getPos().x;
        int cz = holder.getPos().z;
        for (int i = 0; i < world.playerEntities.size(); i++) {
            net.minecraft.entity.player.EntityPlayer p = world.playerEntities.get(i);
            if (p == null) continue;
            int px = ((int) Math.floor(p.posX)) >> 4;
            int pz = ((int) Math.floor(p.posZ)) >> 4;
            int dx = cx - px;
            int dz = cz - pz;
            if (dx * dx + dz * dz <= limitSq) {
                return true;
            }
        }
        return false;
    }

    private static boolean isForwardFlightCone(StatusHolder holder) {
        if (holder == null || holder.getWorld() == null || holder.getWorld().playerEntities.isEmpty()) {
            return false;
        }
        WorldServer world = holder.getWorld();
        int cx = holder.getPos().x;
        int cz = holder.getPos().z;
        for (int i = 0; i < world.playerEntities.size(); i++) {
            net.minecraft.entity.player.EntityPlayer p = world.playerEntities.get(i);
            if (p == null) continue;
            double vx = p.motionX;
            double vz = p.motionZ;
            if (vx * vx + vz * vz < 0.01d) continue;
            double dx = cx - (p.posX / 16.0d);
            double dz = cz - (p.posZ / 16.0d);
            if (dx * vx + dz * vz > 0.0d) {
                return true;
            }
        }
        return false;
    }

    void drainPendingRequests() {
        // Never admit new generations during a save: unloadarea's drops call this
        // from the server thread, which otherwise starts features while saveAll is
        // iterating Recurrent Complex's saved data.
        if (isQuiescing() || isSaveWindowActive()) {
            return;
        }
        refreshPendingPrioritiesIfNeeded();
        int maxInFlight = getMaxInFlightWindow();
        int carverLimit = com.cleanroommc.worldflow.pipeline.otg.MemoryBudget.carverHaloCap(
                GenerationWorkerPool.getMaxTotalWorkers());
        // Halo CARVERS have their own bounded budget; stale entries (upgraded to FULL, removed)
        // are skipped without O(n) queue removal. Upgraded hooks are re-queued in FULL queue.
        while (this.carverInFlightCount.get() < carverLimit && !this.pendingCarverQueue.isEmpty()) {
            StatusHolder holder = this.pendingCarverQueue.poll();
            if (holder == null) break;
            DimChunkKey key = holder.getDimChunkKey();
            if (holder.isDone()) {
                this.pendingRequests.remove(key, holder);
                continue;
            }
            if (this.pendingRequests.get(key) != holder) {
                continue;
            }
            if (holder.getTargetStatus() != ChunkStatus.CARVERS) {
                enqueuePendingFull(holder);
                continue;
            }
            this.promotePending(key, holder);
        }
        // Barrier-closing priority: scan ONLY parkedFeaturesDoneSet instead of all inFlight.values().
        int barrierPromoteCap = maxInFlight + Math.max(16, GenerationWorkerPool.getMaxTotalWorkers() * 2);
        if (!this.parkedFeaturesDoneSet.isEmpty() && activeFullInFlightCount() < barrierPromoteCap) {
            for (StatusHolder fd : this.parkedFeaturesDoneSet) {
                if (activeFullInFlightCount() >= barrierPromoteCap) {
                    break;
                }
                if (fd == null || !fd.isFeaturesDone() || fd.isLightScheduled() || fd.isDone() || fd.isAbandoned()) {
                    this.parkedFeaturesDoneSet.remove(fd);
                    continue;
                }
                int dim = fd.getDimension();
                int cx = fd.getPos().x;
                int cz = fd.getPos().z;
                for (int dx = -1; dx <= 1; dx++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        if (dx == 0 && dz == 0) continue;
                        DimChunkKey nKey = DimChunkKey.of(dim, cx + dx, cz + dz);
                        StatusHolder nPending = this.pendingRequests.get(nKey);
                        if (nPending != null && nPending.getTargetStatus() == ChunkStatus.FULL
                                && !nPending.isDone() && !nPending.isAbandoned()) {
                            this.promotePending(nKey, nPending);
                        }
                    }
                }
            }
        }
        if (this.featuresDoneInFlightCount.get() > lightBarrierReserve()) {
            return;
        }
        int admitCap = com.cleanroommc.worldflow.pipeline.otg.MemoryBudget.softBackpressure()
                ? Math.min(maxInFlight, minProgressFloor())
                : maxInFlight;
        int lightHaloLimit = lightHaloAdmissionLimit();
        while (activeFullInFlightCount() < admitCap
                && this.fullTargetInFlightCount.get() < lightHaloLimit
                && !this.pendingRequestQueue.isEmpty()) {
            StatusHolder holder = this.pendingRequestQueue.poll();
            if (holder == null) break;
            holder.clearFullQueueQueued();
            DimChunkKey key = holder.getDimChunkKey();
            if (holder.isDone()) {
                this.pendingRequests.remove(key, holder);
                continue;
            }
            if (this.pendingRequests.get(key) != holder) {
                continue;
            }
            if (holder.getTargetStatus() != ChunkStatus.FULL) {
                if (holder.getTargetStatus() == ChunkStatus.CARVERS) {
                    this.pendingCarverQueue.add(holder);
                }
                continue;
            }
            // Cancel stale UNSTARTED player tickets far outside viewDistance + 6 (teleports/waystones).
            if (holder.getInitialPriority() == GenerationPriority.PLAYER
                    && !holder.isCarversDone()
                    && !isInsidePlayerRange(holder, 6)) {
                this.pendingRequests.remove(key, holder);
                java.util.concurrent.CancellationException cancelled =
                        new java.util.concurrent.CancellationException("Stale unstarted chunk ticket outside viewDistance+6");
                holder.markAbandoned();
                holder.getCarversFuture().completeExceptionally(cancelled);
                holder.getFeaturesDoneFuture().completeExceptionally(cancelled);
                holder.getWorkerDoneFuture().completeExceptionally(cancelled);
                holder.getFuture().completeExceptionally(cancelled);
                continue;
            }
            this.promotePending(key, holder);
        }
    }

    public void quiesceAndDrain(WorldServer world, long timeoutMs) {
        long wfQuiesceStart = System.nanoTime();
        com.cleanroommc.worldflow.debug.WorldFlowTrace.log("QUIESCE_START", "dim", world != null ? world.provider.getDimension() : -999,
                "timeoutMs", timeoutMs, "inFlight", this.inFlight.size(), "pending", this.pendingRequests.size(),
                "activeWorkers", GenerationWorkerPool.getInstance().getActiveWorkerCount(),
                "queue", GenerationWorkerPool.getInstance().getQueueSize());
        // Stop external producers (bench/pregen threads) from feeding new chunks while we
        // drain and while the save runs. Otherwise workers keep decorating during the save,
        // and mods that touch MapStorage (Recurrent Complex saved data) race the main thread.
        // The window is extended by WorldServerSaveMixin; the deadline auto-expires if the
        // save never reports completion.
        beginQuiesce(timeoutMs + 5000L);
        try {
            drainPendingRequests();
            long deadline = System.currentTimeMillis() + timeoutMs;
            boolean isServerThread = world.getMinecraftServer() != null && world.getMinecraftServer().isCallingFromMinecraftThread();
            quiesceAndDrain0(world, timeoutMs, deadline, isServerThread);
        } finally {
            endQuiesce();
            com.cleanroommc.worldflow.debug.WorldFlowTrace.log("QUIESCE_END",
                    "dim", world != null ? world.provider.getDimension() : -999,
                    "durationNs", System.nanoTime() - wfQuiesceStart, "inFlight", this.inFlight.size(),
                    "pending", this.pendingRequests.size(), "activeWriters", hasActiveFeatureWriters(),
                    "activeWorkers", GenerationWorkerPool.getInstance().getActiveWorkerCount());
        }
    }

    private void forceScheduleLightForQuiesce(StatusHolder holder) {
        if (holder == null || holder.isDone() || holder.isAbandoned()
                || holder.isWorkerDone() || !holder.isFeaturesDone()) {
            return;
        }
        if (!holder.markLightScheduled()) {
            return;
        }
        holder.clearLightWaitKeys();
        holder.setLitWithCompleteNeighbours(false);
        WorldServer world = holder.getWorld();
        ChunkPos pos = holder.getPos();
        int dim = holder.getDimension();
        int cx = pos.x;
        int cz = pos.z;
        ProtoChunk[] baseStencil = holder.getFeatureNeighbourhood();
        ProtoChunk[] lightStencil = new ProtoChunk[9];
        lightStencil[4] = holder.getProtoChunk();
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) continue;
                int slot = (dx + 1) * 3 + (dz + 1);
                int nx = cx + dx;
                int nz = cz + dz;
                if (worldflow$loadedChunk(world, nx, nz) != null) {
                    continue;
                }
                DimChunkKey nKey = DimChunkKey.of(dim, nx, nz);
                StatusHolder nHolder = this.inFlight.get(nKey);
                if (nHolder != null && nHolder.getProtoChunk() != null && nHolder.getProtoChunk().getChunk() != null) {
                    lightStencil[slot] = nHolder.getProtoChunk();
                    continue;
                }
                ProtoChunk cached = this.retainedProtos.get(nKey);
                if (cached == null) cached = this.neighbourCache.get(nKey);
                if (cached != null && cached.getWorld() == world) {
                    lightStencil[slot] = cached;
                    continue;
                }
                if (baseStencil != null && baseStencil[slot] != null && baseStencil[slot].getWorld() == world) {
                    lightStencil[slot] = baseStencil[slot];
                }
            }
        }
        scheduleDecoupledLightStage(holder, world, pos, holder.getProtoChunk(), lightStencil, holder.getFeatureStageStartNanos());
    }

    private void quiesceAndDrain0(WorldServer world, long timeoutMs, long deadline, boolean isServerThread) {
        long quiesceStartMs = System.currentTimeMillis();
        if (isServerThread) {
            // Main server tick thread: pump PublishManager and drain scheduled main-thread
            // retries (e.g. RETRY_BASE_MAIN) so Server thread never self-deadlocks during quiesce.
            while (System.currentTimeMillis() < deadline) {
                drainServerScheduledTasks(world);
                drainDeferredRegionLocks();
                PublishManager.INSTANCE.tick(world, Integer.MAX_VALUE);
                if (GenerationWorkerPool.getInstance().getActiveWorkerCount() == 0
                        && !hasActiveFeatureWriters()
                        && !this.reservedCenters.isEmpty()) {
                    this.reservedCenters.entrySet().removeIf(e -> {
                        StatusHolder ih = this.inFlight.get(e.getKey());
                        return ih == null || ih.isDone() || ih.isAbandoned();
                    });
                }
                boolean hasUnfinished = false;
                boolean forceLight = (System.currentTimeMillis() - quiesceStartMs) >= 2000L;
                boolean poolIdle = GenerationWorkerPool.getInstance().getActiveWorkerCount() == 0
                        && GenerationWorkerPool.getInstance().getQueueSize() == 0;
                for (StatusHolder holder : this.inFlight.values()) {
                    if (holder.getWorld() == world && !holder.isDone()) {
                        if (holder.isWorkerDone() || holder.getCurrentStatus().isAtLeast(ChunkStatus.LIGHT)) {
                            PublishManager.INSTANCE.publishChunk(world, holder);
                        } else if (holder.getCurrentStatus() == ChunkStatus.FEATURES_DONE) {
                            hasUnfinished = true;
                            if (holder.isDeferredRegionLock()) {
                                drainDeferredRegionLocks();
                            } else if (!holder.isLightScheduled() && !holder.isLightRunning()) {
                                if (forceLight) {
                                    forceScheduleLightForQuiesce(holder);
                                } else {
                                    checkAndScheduleLight(holder);
                                }
                            } else {
                                pump(holder);
                            }
                        } else {
                            hasUnfinished = true;
                            if (holder.getCurrentStatus() == ChunkStatus.CARVERS && holder.isCarversDone()) {
                                if (holder.isDeferredRegionLock()) {
                                    drainDeferredRegionLocks();
                                } else if (holder.isFeaturesScheduled() && !holder.isFeaturesRunning()
                                        && !holder.isSerialPending() && poolIdle && forceLight) {
                                    // Recover any CARVERS holder whose scheduled feature task was dropped/errored.
                                    holder.cancelRegionLockRequest();
                                    holder.releaseRegionLockToken();
                                    holder.resetFeaturesScheduled();
                                    checkAndScheduleFeatures(holder);
                                } else if (!holder.isFeaturesScheduled()
                                        && !holder.isFeaturesRunning() && !holder.isSerialPending()) {
                                    int hcx = holder.getPos().x;
                                    int hcz = holder.getPos().z;
                                    for (int dx = -1; dx <= 1; dx++) {
                                        for (int dz = -1; dz <= 1; dz++) {
                                            if (dx == 0 && dz == 0) continue;
                                            DimChunkKey nKey = DimChunkKey.of(world, hcx + dx, hcz + dz);
                                            StatusHolder p = this.pendingRequests.get(nKey);
                                            if (p != null && p.isCarversDone() && p.getProtoChunk() != null
                                                    && p.getProtoChunk().getChunk() != null) {
                                                putNeighbourCache(nKey, p.getProtoChunk());
                                            } else if (p != null && !p.isCarversDone() && !p.isBaseGenRunning()
                                                    && !p.isDone() && !p.isAbandoned()
                                                    && p.markBaseGenScheduled()) {
                                                GenerationWorkerPool.getInstance().executeBaseGen(p, () -> executeBaseGeneration(p));
                                            }
                                        }
                                    }
                                    checkAndScheduleFeatures(holder);
                                }
                            }
                        }
                    }
                }
                if (!hasUnfinished
                        && com.cleanroommc.worldflow.pipeline.GenerationWorkerPool.getInstance().getActiveWorkerCount() == 0
                        && com.cleanroommc.worldflow.pipeline.GenerationWorkerPool.getInstance().getQueueSize() == 0) {
                    // Unstarted chunks in pendingRequests have no active workers and do not
                    // touch MapStorage or NBT; never stall save/shutdown waiting for them.
                    break;
                }
                try {
                    Thread.sleep(5);
                } catch (InterruptedException e) {
                    break;
                }
            }
            PublishManager.INSTANCE.tick(world, Integer.MAX_VALUE);
            // Save fence: apply any pending cross-chunk light deltas before NBT serialization.
            com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView.applyPendingLightDeltas(world);
        } else {
            // Off-thread caller: await in-flight chunks using getFuture().get(remaining)
            for (StatusHolder holder : this.inFlight.values()) {
                if (holder.getWorld() == world && !holder.isDone()) {
                    long remaining = Math.max(10, deadline - System.currentTimeMillis());
                    try {
                        holder.getFuture().get(remaining, TimeUnit.MILLISECONDS);
                    } catch (Throwable ignored) {
                        Chunk chunk = holder.getProtoChunk().getChunk();
                        if (chunk != null) {
                            world.addScheduledTask(() -> PublishManager.INSTANCE.publishChunk(world, holder));
                        }
                    }
                }
            }
        }

        // 2. Wait for workers whose holders were already removed (e.g. unloadarea drops)
        // so no worker can mutate MapStorage-backed mod data during the save.
        while (System.currentTimeMillis() < deadline) {
            GenerationWorkerPool pool = GenerationWorkerPool.getInstance();
            if (pool.getActiveWorkerCount() == 0 && pool.getQueueSize() == 0) break;
            try { Thread.sleep(2L); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
        }


        // 4. Flush all staged blocks for this dimension
        com.cleanroommc.worldflow.cascade.staging.CascadeBlockBuffer.INSTANCE.flushAll(world);
        if (WorldFlowAssertions.enabled()) {
            for (StatusHolder h : this.inFlight.values()) {
                if (h != null && h.getWorld() == world && !h.isDone()) {
                    WorldFlowAssertions.check(false,
                            "M9 save quiesce left unfinished holder [" + h.getPos() + "] stage=" + h.getCurrentStatus());
                }
            }
            WorldFlowAssertions.check(!com.cleanroommc.worldflow.pipeline.GenerationScheduler.getInstance()
                    .hasActiveFeatureWriters(), "M9 save quiesce left active feature writers");
        }

        // 5. Force emit final generation metrics
        forceLogMetrics();
    }

    public int getInFlightCount() {
        return this.inFlight.size();
    }

    /** 128-chunk wavefront for the 32-core target; benchmark overrides this explicitly. */
    public int getMaxInFlightWindow() {
        int configured = this.maxInFlightWindow;
        if (configured <= 0) {
            configured = ModConfig.CONCURRENCY != null ? ModConfig.CONCURRENCY.maxInFlightGenerations : 32;
        }
        int workerCount = GenerationWorkerPool.getMaxTotalWorkers();
        int phaseWindow = com.cleanroommc.worldflow.pipeline.otg.CacheBudget.maxInFlightWindow(workerCount);
        int base = Math.max(configured, phaseWindow);
        int adaptive = com.cleanroommc.worldflow.pipeline.otg.MemoryBudget.adaptiveWindow(base);
        return Math.max(8, Math.min(base, adaptive));
    }

    public void setMaxInFlightWindow(int window) {
        this.maxInFlightWindow = Math.max(1, window);
    }

    /** Register the complete target area before submitting a row-major wavefront. */
    public void registerBatchTargets(WorldServer world, java.util.List<ChunkPos> targets) {
        int dim = DimChunkKey.dimOf(world);
        this.batchTargets.clear();
        this.batchStencilRefs.clear();
        this.completedPhaseTargets.clear();
        this.retainedProtos.clear();
        this.neighbourCache.clear();
        this.neighbourCacheOrder.clear();
        for (ChunkPos pos : targets) {
            this.batchTargets.put(DimChunkKey.of(dim, pos.x, pos.z), Boolean.TRUE);
        }
        for (ChunkPos pos : targets) {
            int refs = 0;
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    if (this.batchTargets.containsKey(DimChunkKey.of(dim, pos.x + dx, pos.z + dz))) {
                        refs++;
                    }
                }
            }
            this.batchStencilRefs.put(DimChunkKey.of(dim, pos.x, pos.z),
                    new java.util.concurrent.atomic.AtomicInteger(refs));
        }
    }

    public boolean isBatchTarget(int dim, long key) {
        return this.batchTargets.containsKey(DimChunkKey.of(dim, key));
    }

    private int neighbourCacheLimit() {
        if (com.cleanroommc.worldflow.pipeline.otg.MemoryBudget.softBackpressure()) {
            return 512;
        }
        return Math.max(512, Math.min(4096, getMaxInFlightWindow() * 6));
    }

    private void putNeighbourCache(DimChunkKey key, ProtoChunk proto) {
        this.neighbourCache.put(key, proto);
        this.neighbourCacheOrder.add(key);
        int limit = neighbourCacheLimit();
        while (this.neighbourCache.size() > limit) {
            DimChunkKey old = this.neighbourCacheOrder.poll();
            if (old == null) break;
            if (!old.equals(key)) {
                this.neighbourCache.remove(old);
            }
        }
    }

    /** Stage 4 notification: hold terrain until all target chunks in its 3x3 have published. */
    public void onChunkPublished(WorldServer world, StatusHolder holder) {
        if (holder == null || !this.batchTargets.containsKey(holder.getDimChunkKey())) {
            return;
        }
        int dim = holder.getDimension();
        int cx = holder.getPos().x;
        int cz = holder.getPos().z;
        this.retainedProtos.put(holder.getDimChunkKey(), holder.getProtoChunk());
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                DimChunkKey nKey = DimChunkKey.of(dim, cx + dx, cz + dz);
                java.util.concurrent.atomic.AtomicInteger ref = this.batchStencilRefs.get(nKey);
                if (ref != null && ref.decrementAndGet() == 0) {
                    releaseTarget(world, nKey);
                }
            }
        }
    }

    private void releaseTarget(WorldServer world, DimChunkKey key) {
        this.batchStencilRefs.remove(key);
        this.retainedProtos.remove(key);
        this.batchTargets.remove(key);
        int x = key.getX();
        int z = key.getZ();
        if (world == null) return;
        Chunk chunk = worldflow$loadedChunk(world, x, z);
        if (chunk == null) return;
        com.google.common.collect.ImmutableSetMultimap<ChunkPos, net.minecraftforge.common.ForgeChunkManager.Ticket> persistent =
                net.minecraftforge.common.ForgeChunkManager.getPersistentChunksFor(world);
        boolean ticketed = !persistent.isEmpty() && persistent.containsKey(new ChunkPos(x, z));
        if (!ticketed) {
            // queueUnload is required for the disk writer; the refcount guarantees no
            // target feature can read this chunk again.
            world.getChunkProvider().queueUnload(chunk);
        }
    }

    /**
     * Chunks touched by an in-flight holder's 3x3 feature window. The batch unload
     * sweep must not queue these: a feature may read a published neighbour at any time.
     */
    public java.util.Set<Long> getProtectedChunkKeys(int dim) {
        // Live per-dimension view maintained incrementally on in-flight add/remove.
        ConcurrentHashMap<Long, java.util.concurrent.atomic.AtomicInteger> map = this.protectedRefCounts.get(dim);
        return map == null ? java.util.Collections.emptySet() : java.util.Collections.unmodifiableSet(map.keySet());
    }

    public long getParallelCount() {
        return this.parallelCount.get();
    }

    public long getSerializedCount() {
        return this.serializedCount.get();
    }

    public long getTotalBaseGenCount() {
        return this.totalBaseGenCount.get();
    }

    public long getTotalBaseGenNanos() {
        return this.totalBaseGenNanos.get();
    }

    public long getTotalFeaturesCount() {
        return this.totalFeaturesCount.get();
    }

    public long getTotalFeaturesNanos() {
        return this.totalFeaturesNanos.get();
    }
}
