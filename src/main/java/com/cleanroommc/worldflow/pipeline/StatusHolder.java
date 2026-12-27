package com.cleanroommc.worldflow.pipeline;

import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Tracks a chunk in-flight through the parallel generation pipeline,
 * including its dependencies, futures, priority, and ProtoChunk state.
 */
public class StatusHolder implements Comparable<StatusHolder> {

    private final WorldServer world;
    private final int dimension;
    private final ChunkPos pos;
    private final long chunkKey;
    private final DimChunkKey dimChunkKey;
    private final ProtoChunk protoChunk;
    private final CompletableFuture<Chunk> future = new CompletableFuture<>();
    private final CompletableFuture<Chunk> carversFuture = new CompletableFuture<>();
    private final CompletableFuture<Chunk> featuresDoneFuture = new CompletableFuture<>();
    private final CompletableFuture<Chunk> workerDoneFuture = new CompletableFuture<>();

    private final AtomicReference<ChunkStatus> targetStatus;
    private final AtomicBoolean carverOnlyFinished = new AtomicBoolean(false);
    private final AtomicInteger priorityScore = new AtomicInteger(0);
    private final long submissionTimeNanos;
    private final GenerationPriority initialPriority;
    private volatile boolean skipGhostCleanup = false;

    private final java.util.concurrent.atomic.AtomicBoolean ownDecorationDone = new java.util.concurrent.atomic.AtomicBoolean(false);
    private volatile long ownDecorationDoneNanos = 0L;
    private final java.util.concurrent.atomic.AtomicBoolean publishEnqueued = new java.util.concurrent.atomic.AtomicBoolean(false);
    private final java.util.concurrent.atomic.AtomicBoolean inPublishQueue = new java.util.concurrent.atomic.AtomicBoolean(false);
    private volatile long publishEnqueuedAtNanos = 0L;
    /** BO4 canonical planner lane stage (worker never blocks waiting for plot locks). */
    private final java.util.concurrent.atomic.AtomicBoolean planScheduled = new java.util.concurrent.atomic.AtomicBoolean(false);
    private final java.util.concurrent.atomic.AtomicBoolean planDone = new java.util.concurrent.atomic.AtomicBoolean(false);
    /** In-flight category accounting: 0=untracked, 1=carver-only, 2=FULL, 3=removed. */
    private final AtomicInteger inFlightTrackState = new AtomicInteger(0);
    private final java.util.concurrent.atomic.AtomicBoolean fullQueueQueued = new java.util.concurrent.atomic.AtomicBoolean(false);
    private final java.util.concurrent.atomic.AtomicBoolean baseGenScheduled = new java.util.concurrent.atomic.AtomicBoolean(false);
    private final java.util.concurrent.atomic.AtomicBoolean baseGenRunning = new java.util.concurrent.atomic.AtomicBoolean(false);
    private volatile long baseGenScheduledAtNanos = 0L;
    private final java.util.concurrent.atomic.AtomicBoolean featuresScheduled = new java.util.concurrent.atomic.AtomicBoolean(false);
    private final java.util.concurrent.atomic.AtomicBoolean featuresRunning = new java.util.concurrent.atomic.AtomicBoolean(false);
    private volatile long featuresScheduledAtNanos = 0L;
    private final java.util.concurrent.atomic.AtomicBoolean featuresDone = new java.util.concurrent.atomic.AtomicBoolean(false);
    private final java.util.concurrent.atomic.AtomicBoolean featuresDoneCounted = new java.util.concurrent.atomic.AtomicBoolean(false);
    private volatile long featuresDoneNanos = 0L;
    private final java.util.concurrent.atomic.AtomicBoolean lightScheduled = new java.util.concurrent.atomic.AtomicBoolean(false);
    private volatile long lightScheduledAtNanos = 0L;
    private final java.util.concurrent.atomic.AtomicBoolean lightRunning = new java.util.concurrent.atomic.AtomicBoolean(false);
    private volatile boolean litWithCompleteNeighbours = false;
    private volatile net.minecraft.network.play.server.SPacketChunkData preEncodedPacket;
    private volatile String lastWorkerName = "none";

    /** 3x3 stencil snapshot indexed by (dx+1)*3+(dz+1); kept so a main-thread retry
     *  can re-run the exact same population instead of publishing a partial chunk. */
    private volatile ProtoChunk[] featureNeighbourhood;

    /** Neighbour keys whose carver completion already has a wake callback for this holder.
     *  Prevents unbounded callback registration storms on the same future. */
    private final java.util.Set<Long> featureWaitKeys =
            java.util.Collections.synchronizedSet(new java.util.HashSet<Long>());

    public boolean markFeatureWaitKey(long key) {
        return this.featureWaitKeys.add(key);
    }

    public void clearFeatureWaitKeys() {
        this.featureWaitKeys.clear();
    }

    /** Neighbour keys whose FEATURES_DONE completion already has a wake callback for this holder. */
    private final java.util.Set<Long> lightWaitKeys =
            java.util.Collections.synchronizedSet(new java.util.HashSet<Long>());

    public boolean markLightWaitKey(long key) {
        return this.lightWaitKeys.add(key);
    }

    public void clearLightWaitKeys() {
        this.lightWaitKeys.clear();
    }

    /** First time the 3x3 phase-dep gate blocked this chunk (advisory timeout). */
    private volatile long phaseDepWaitStartNanos = 0L;

    /** Non-blocking spatial lock handle held during FEATURES + LIGHT. */
    private volatile AsyncRegionLock.LockRequest regionLockRequest;
    private volatile AsyncRegionLock.LockToken regionLockToken;
    private volatile boolean deferredRegionLock;

    public boolean isDeferredRegionLock() {
        return this.deferredRegionLock;
    }

    public void setDeferredRegionLock(boolean deferred) {
        this.deferredRegionLock = deferred;
    }

    public synchronized void setRegionLockRequest(AsyncRegionLock.LockRequest req) {
        if (this.abandoned.get() || this.isDone()) {
            if (req != null) {
                req.cancel();
            }
            return;
        }
        AsyncRegionLock.LockRequest prev = this.regionLockRequest;
        this.regionLockRequest = req;
        if (prev != null && prev != req) {
            prev.cancel();
        }
    }

    public AsyncRegionLock.LockRequest getRegionLockRequest() {
        return this.regionLockRequest;
    }

    public synchronized void cancelRegionLockRequest() {
        AsyncRegionLock.LockRequest req = this.regionLockRequest;
        this.regionLockRequest = null;
        if (req != null) {
            req.cancel();
        }
    }

    public synchronized void setRegionLockToken(AsyncRegionLock.LockToken token) {
        if (token != null && (this.abandoned.get() || this.isDone())) {
            token.release();
            return;
        }
        AsyncRegionLock.LockToken prev = this.regionLockToken;
        this.regionLockToken = token;
        this.regionLockRequest = null;
        if (prev != null && prev != token) {
            prev.release();
        }
    }

    public AsyncRegionLock.LockToken getRegionLockToken() {
        return this.regionLockToken;
    }

    public synchronized void releaseRegionLockToken() {
        this.deferredRegionLock = false;
        AsyncRegionLock.LockToken token = this.regionLockToken;
        this.regionLockToken = null;
        if (token != null) {
            token.release();
        }
    }

    /** Guards the one allowed main-thread regeneration retry. */
    private final java.util.concurrent.atomic.AtomicBoolean mainThreadRetry =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private final java.util.concurrent.atomic.AtomicBoolean abandoned =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    /** 9-phase residue color: computePhase(x, z). */
    private final int phase;
    /** Earlier-phase target neighbours in this chunk's 3x3 stencil. */
    private final AtomicInteger pendingPhaseDeps = new AtomicInteger(0);
    /** Request-order sequence key used to order overlapping 5x5 stencil writers. */
    private volatile long orderSeq = 0L;
    /** Dense FULL-request order for the single-writer BO4 planner gate. */
    private volatile long planOrder = 0L;
    /** Dense FULL-target request order for strict-stock serialized feature/RNG chain. */
    private volatile long fullOrder = 0L;
    /** Older neighboring FULL/halo holder keys this holder must wait for before features. */
    private volatile long[] featureDependencyKeys = new long[0];
    /** Ensures notifyPhaseDependents fires at most once per holder. */
    private final AtomicBoolean phaseDepsNotified = new AtomicBoolean(false);
    /** Resumable per-generator continuation index. */
    private final AtomicInteger nextGeneratorIndex = new AtomicInteger(0);
    private volatile long featureStageStartNanos = 0L;
    /** Target chunks in this chunk's 3x3 stencil whose Stage 3/4 results may read it. */
    private final AtomicInteger stencilTargetRefs = new AtomicInteger(0);
    private final java.util.concurrent.atomic.AtomicBoolean stencilReleased = new java.util.concurrent.atomic.AtomicBoolean(false);

    public StatusHolder(WorldServer world, int x, int z, ChunkStatus targetStatus, GenerationPriority priority) {
        this.world = world;
        this.dimension = DimChunkKey.dimOf(world);
        this.pos = new ChunkPos(x, z);
        this.chunkKey = ChunkPos.asLong(x, z);
        this.dimChunkKey = new DimChunkKey(this.dimension, this.chunkKey);
        this.targetStatus = new AtomicReference<>(targetStatus);
        this.initialPriority = priority != null ? priority : GenerationPriority.BACKGROUND;
        this.protoChunk = new ProtoChunk(world, x, z);
        this.phase = com.cleanroommc.worldflow.pipeline.stride.SpatialStrideScheduler.computePhase(x, z);
        this.submissionTimeNanos = System.nanoTime();
        this.priorityScore.set(this.initialPriority.getWeight() * 10000);
        if (this.initialPriority == GenerationPriority.IMMEDIATE || this.initialPriority == GenerationPriority.PREGENERATOR) {
            this.skipGhostCleanup = true;
        }
    }

    public WorldServer getWorld() {
        return this.world;
    }

    public ChunkPos getPos() {
        return this.pos;
    }

    public long getChunkKey() {
        return this.chunkKey;
    }

    public int getDimension() {
        return this.dimension;
    }

    public DimChunkKey getDimChunkKey() {
        return this.dimChunkKey;
    }

    public ProtoChunk getProtoChunk() {
        return this.protoChunk;
    }

    public ProtoChunk[] getFeatureNeighbourhood() {
        return this.featureNeighbourhood;
    }

    public void setFeatureNeighbourhood(ProtoChunk[] neighbourhood) {
        this.featureNeighbourhood = neighbourhood;
    }

    public long getPhaseDepWaitStartNanos() {
        return this.phaseDepWaitStartNanos;
    }

    public void markPhaseDepWaitStart() {
        if (this.phaseDepWaitStartNanos == 0L) {
            this.phaseDepWaitStartNanos = System.nanoTime();
        }
    }

    /** @return true only for the first caller, i.e. the one retry we allow. */
    public boolean markMainThreadRetry() {
        return this.mainThreadRetry.compareAndSet(false, true);
    }

    public CompletableFuture<Chunk> getFuture() {
        return this.future;
    }

    public CompletableFuture<Chunk> getCarversFuture() {
        return this.carversFuture;
    }

    public CompletableFuture<Chunk> getFeaturesDoneFuture() {
        return this.featuresDoneFuture;
    }

    public CompletableFuture<Chunk> getWorkerDoneFuture() {
        return this.workerDoneFuture;
    }

    public boolean isFeaturesDone() {
        return this.featuresDone.get() || this.featuresDoneFuture.isDone()
                || this.getCurrentStatus().isAtLeast(ChunkStatus.FEATURES_DONE);
    }

    public boolean markFeaturesDone() {
        boolean won = this.featuresDone.compareAndSet(false, true);
        if (won) {
            this.featuresDoneNanos = System.nanoTime();
        }
        return won;
    }

    public long getFeaturesDoneNanos() {
        return this.featuresDoneNanos;
    }

    public boolean markFeaturesDoneCounted() {
        return this.featuresDoneCounted.compareAndSet(false, true);
    }

    public boolean unmarkFeaturesDoneCounted() {
        return this.featuresDoneCounted.compareAndSet(true, false);
    }

    public boolean markLightScheduled() {
        boolean won = this.lightScheduled.compareAndSet(false, true);
        if (won) {
            this.lightScheduledAtNanos = System.nanoTime();
        }
        return won;
    }

    public boolean isLightScheduled() {
        return this.lightScheduled.get();
    }

    public void resetLightScheduled() {
        this.lightScheduled.set(false);
    }

    public long getLightScheduledAtNanos() {
        return this.lightScheduledAtNanos;
    }

    public boolean wasLitWithCompleteNeighbours() {
        return this.litWithCompleteNeighbours;
    }

    public void setLitWithCompleteNeighbours(boolean complete) {
        this.litWithCompleteNeighbours = complete;
    }

    public boolean isWorkerDone() {
        return this.workerDoneFuture.isDone();
    }

    public boolean isCarversDone() {
        return this.carversFuture.isDone();
    }

    public GenerationPriority getInitialPriority() {
        return this.initialPriority;
    }

    public boolean isSkipGhostCleanup() {
        return this.skipGhostCleanup;
    }

    public void setSkipGhostCleanup(boolean skip) {
        this.skipGhostCleanup = skip;
    }

    public boolean isPlayerRequested() {
        return this.initialPriority == GenerationPriority.PLAYER;
    }

    public ChunkStatus getCurrentStatus() {
        return this.protoChunk.getStatus();
    }

    public void setCurrentStatus(ChunkStatus status) {
        this.protoChunk.setStatus(status);
    }

    private final AtomicBoolean serialPending = new AtomicBoolean(false);

    public boolean isSerialPending() { return this.serialPending.get(); }
    public void setSerialPending(boolean pending) { this.serialPending.set(pending); }

    public ChunkStatus getTargetStatus() {
        return this.targetStatus.get();
    }

    public void setTargetStatus(ChunkStatus status) {
        while (true) {
            ChunkStatus current = this.targetStatus.get();
            if (!status.isAtLeast(current)) {
                return;
            }
            if (this.targetStatus.compareAndSet(current, status)) {
                return;
            }
        }
    }

    /**
     * Atomically decides whether this holder is a CARVERS-only neighbour request.
     * If a FULL request upgrades the target first, this returns false and base gen
     * continues to features instead of discarding the holder. A late upgrader sees
     * {@link #isCarverOnlyFinished()} and creates a fresh FULL holder.
     */
    public synchronized boolean tryFinishCarverOnly() {
        if (this.targetStatus.get() == ChunkStatus.CARVERS) {
            this.carverOnlyFinished.set(true);
            return true;
        }
        return false;
    }

    public boolean isCarverOnlyFinished() {
        return this.carverOnlyFinished.get();
    }

    public int getPriorityScore() {
        return this.priorityScore.get();
    }

    public void bumpPriority(GenerationPriority priority) {
        int score = priority.getWeight() * 10000;
        this.priorityScore.accumulateAndGet(score, Math::max);
    }

    public void setPriorityScore(int score) {
        this.priorityScore.set(score);
    }

    public void adjustPriorityScore(int scoreDelta) {
        this.priorityScore.addAndGet(scoreDelta);
    }

    public long getSubmissionTimeNanos() {
        return this.submissionTimeNanos;
    }

    public boolean isAbandoned() {
        return this.abandoned.get();
    }

    public void markAbandoned() {
        this.abandoned.set(true);
    }

    public boolean isDone() {
        return this.future.isDone() || this.getCurrentStatus() == ChunkStatus.FULL;
    }

    public int getPendingWriters() {
        return GenerationScheduler.getInstance().getPendingWritersCount(this);
    }

    public int incrementPendingWriters() {
        return getPendingWriters();
    }

    public int decrementPendingWriters() {
        return getPendingWriters();
    }

    public boolean isOwnDecorationDone() {
        return this.ownDecorationDone.get();
    }

    public void setOwnDecorationDone(boolean done) {
        if (done && this.ownDecorationDoneNanos == 0L) {
            this.ownDecorationDoneNanos = System.nanoTime();
        }
        this.ownDecorationDone.set(done);
    }

    public long getOwnDecorationDoneNanos() {
        return this.ownDecorationDoneNanos;
    }

    public boolean markPublishEnqueued() {
        boolean won = this.publishEnqueued.compareAndSet(false, true);
        if (won) {
            this.publishEnqueuedAtNanos = System.nanoTime();
        }
        return won;
    }

    public boolean isPublishEnqueued() {
        return this.publishEnqueued.get();
    }

    public long getPublishEnqueuedAtNanos() {
        return this.publishEnqueuedAtNanos;
    }

    public void resetPublishEnqueued() {
        this.publishEnqueuedAtNanos = 0L;
        this.publishEnqueued.set(false);
    }

    public boolean markInPublishQueue() {
        return this.inPublishQueue.compareAndSet(false, true);
    }

    public void clearInPublishQueue() {
        this.inPublishQueue.set(false);
    }

    public boolean isInPublishQueue() {
        return this.inPublishQueue.get();
    }

    /** @return 1 if tracked as carver, 2 if tracked as full, 0 if already tracked/removed. */
    public int trackInFlight(boolean carver) {
        int target = carver ? 1 : 2;
        while (true) {
            int cur = this.inFlightTrackState.get();
            if (cur != 0) return 0;
            if (this.inFlightTrackState.compareAndSet(0, target)) return target;
        }
    }

    /** @return true only if this call changed carver -> full. */
    public boolean tryUpgradeTrackedToFull() {
        return this.inFlightTrackState.compareAndSet(1, 2);
    }

    /** @return old category removed (1=carver, 2=full), 0 if not tracked/removed. */
    public int untrackInFlight() {
        while (true) {
            int cur = this.inFlightTrackState.get();
            if (cur == 3 || cur == 0) {
                if (this.inFlightTrackState.compareAndSet(cur, 3)) return 0;
                continue;
            }
            if (this.inFlightTrackState.compareAndSet(cur, 3)) return cur;
        }
    }

    public boolean markFullQueueQueued() {
        return this.fullQueueQueued.compareAndSet(false, true);
    }

    public void clearFullQueueQueued() {
        this.fullQueueQueued.set(false);
    }

    public boolean markPlanScheduled() {
        return this.planScheduled.compareAndSet(false, true);
    }

    public boolean isPlanScheduled() {
        return this.planScheduled.get();
    }

    public void setPlanDone() {
        this.planDone.set(true);
    }

    public boolean isPlanDone() {
        return this.planDone.get();
    }

    /** True exactly once: guards against duplicate BaseGen submissions. */
    public boolean markBaseGenScheduled() {
        boolean ok = this.baseGenScheduled.compareAndSet(false, true);
        if (ok) {
            this.baseGenScheduledAtNanos = System.nanoTime();
        }
        return ok;
    }

    public void resetBaseGenScheduled() {
        this.baseGenScheduled.set(false);
    }

    public boolean isBaseGenScheduled() {
        return this.baseGenScheduled.get();
    }

    public void setBaseGenRunning(boolean running) {
        this.baseGenRunning.set(running);
    }

    public boolean isBaseGenRunning() {
        return this.baseGenRunning.get();
    }

    public long getBaseGenScheduledAtNanos() {
        return this.baseGenScheduledAtNanos;
    }

    /** True exactly once: guards against duplicate feature submissions. */
    public boolean markFeaturesScheduled() {
        boolean ok = this.featuresScheduled.compareAndSet(false, true);
        if (ok) {
            this.featuresScheduledAtNanos = System.nanoTime();
        }
        return ok;
    }

    public boolean isFeaturesScheduled() {
        return this.featuresScheduled.get();
    }

    public long getFeaturesScheduledAtNanos() {
        return this.featuresScheduledAtNanos;
    }

    /** Allow a retry after a wedged/stuck feature task. */
    public void resetFeaturesScheduled() {
        this.featuresScheduled.set(false);
    }

    /** Set while a feature task is actually executing on a worker. */
    public void setFeaturesRunning(boolean running) {
        this.featuresRunning.set(running);
    }

    public boolean isFeaturesRunning() {
        return this.featuresRunning.get();
    }

    public void setLightRunning(boolean running) {
        this.lightRunning.set(running);
    }

    public boolean isLightRunning() {
        return this.lightRunning.get();
    }

    public net.minecraft.network.play.server.SPacketChunkData getPreEncodedPacket() {
        return this.preEncodedPacket;
    }

    public void setPreEncodedPacket(net.minecraft.network.play.server.SPacketChunkData packet) {
        this.preEncodedPacket = packet;
    }

    public net.minecraft.network.play.server.SPacketChunkData takePreEncodedPacket() {
        net.minecraft.network.play.server.SPacketChunkData p = this.preEncodedPacket;
        this.preEncodedPacket = null;
        return p;
    }

    public int getPhase() {
        return this.phase;
    }

    public int getPendingPhaseDeps() {
        return this.pendingPhaseDeps.get();
    }

    public void initPendingPhaseDeps(int count) {
        this.pendingPhaseDeps.set(Math.max(0, count));
    }

    public int decrementPhaseDeps() {
        while (true) {
            int current = this.pendingPhaseDeps.get();
            if (current <= 0) {
                return current;
            }
            if (this.pendingPhaseDeps.compareAndSet(current, current - 1)) {
                return current - 1;
            }
        }
    }

    public boolean markPhaseDepsNotified() {
        return this.phaseDepsNotified.compareAndSet(false, true);
    }

    public long getOrderSeq() {
        return this.orderSeq;
    }

    public long getPlanOrder() {
        return this.planOrder;
    }

    public long getFullOrder() {
        return this.fullOrder;
    }

    public void setFullOrder(long fullOrder) {
        this.fullOrder = fullOrder;
    }

    public void setPlanOrder(long planOrder) {
        this.planOrder = planOrder;
    }

    public void setOrderSeq(long orderSeq) {
        this.orderSeq = orderSeq;
    }

    public long[] getFeatureDependencyKeys() {
        return this.featureDependencyKeys;
    }

    public void setFeatureDependencyKeys(long[] keys) {
        this.featureDependencyKeys = keys != null ? keys : new long[0];
    }

    public boolean dependsOnKey(long key) {
        long[] keys = this.featureDependencyKeys;
        for (long k : keys) {
            if (k == key) return true;
        }
        return false;
    }

    public void clearFeatureDependencyKey(long key) {
        long[] keys = this.featureDependencyKeys;
        for (int i = 0; i < keys.length; i++) {
            if (keys[i] == key) {
                long[] next = new long[keys.length - 1];
                System.arraycopy(keys, 0, next, 0, i);
                System.arraycopy(keys, i + 1, next, i, keys.length - i - 1);
                this.featureDependencyKeys = next;
                return;
            }
        }
    }

    public int getNextGeneratorIndex() {
        return this.nextGeneratorIndex.get();
    }

    public void setNextGeneratorIndex(int index) {
        this.nextGeneratorIndex.set(Math.max(0, index));
    }

    public long getFeatureStageStartNanos() {
        return this.featureStageStartNanos;
    }

    public void setFeatureStageStartNanos(long nanos) {
        this.featureStageStartNanos = nanos;
    }

    public int getStencilTargetRefs() {
        return this.stencilTargetRefs.get();
    }

    public void initStencilTargetRefs(int count) {
        this.stencilTargetRefs.set(Math.max(0, count));
    }

    public int decrementStencilTargetRefs() {
        return this.stencilTargetRefs.decrementAndGet();
    }

    public boolean markStencilReleased() {
        return this.stencilReleased.compareAndSet(false, true);
    }

    public boolean isStencilReleased() {
        return this.stencilReleased.get();
    }

    public String getLastWorkerName() {
        return this.lastWorkerName;
    }

    public void setLastWorkerName(String lastWorkerName) {
        this.lastWorkerName = lastWorkerName;
    }

    @Override
    public int compareTo(StatusHolder o) {
        // Player-first priority: nearest / forward-cone PLAYER chunks always preempt stale
        // distant submissions. fullOrder breaks ties deterministically within the same priority.
        int p = Integer.compare(o.priorityScore.get(), this.priorityScore.get());
        if (p != 0) {
            return p;
        }
        if (this.targetStatus.get() == ChunkStatus.FULL && o.targetStatus.get() == ChunkStatus.FULL
                && this.fullOrder > 0L && o.fullOrder > 0L) {
            int fo = Long.compare(this.fullOrder, o.fullOrder);
            if (fo != 0) {
                return fo;
            }
        }
        int order = Long.compare(this.orderSeq, o.orderSeq);
        if (order != 0) {
            return order;
        }
        return Long.compare(this.submissionTimeNanos, o.submissionTimeNanos);
    }

    @Override
    public String toString() {
        return "StatusHolder{" +
                "pos=" + this.pos +
                ", status=" + this.getCurrentStatus() +
                ", target=" + this.targetStatus +
                ", priority=" + this.priorityScore.get() +
                '}';
    }
}
