package com.cleanroommc.worldflow.pipeline.lighting;

import com.cleanroommc.worldflow.pipeline.ProtoChunk;
import com.cleanroommc.worldflow.pipeline.isolation.PublishedChunkMirror;
import com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView;
import dev.redstudio.alfheim.lighting.LightingEngine;
import net.minecraft.world.EnumSkyBlock;
import net.minecraft.world.World;
import net.minecraft.world.chunk.Chunk;

import java.util.IdentityHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Per-worker isolated Alfheim-1.7 {@link LightingEngine} instances and fast stencil helpers.
 *
 * <p>Uses an epoch-stamped per-thread map instead of {@code WeakHashMap}: {@link LightingEngine}
 * strongly references its {@link World}, so a {@code WeakHashMap<World, LightingEngine>} would
 * pin unloaded worlds forever. Incrementing {@link #WORLD_EPOCH} via {@link #clearAll()} lets
 * every worker thread drop stale references lazily with zero locks.</p>
 */
public final class AlfheimThreadLocalLight {

    private static final AtomicLong WORLD_EPOCH = new AtomicLong(0L);

    private static final class EpochMap {
        long epoch = -1L;
        final Map<World, LightingEngine> engines = new IdentityHashMap<>();
    }

    private static final ThreadLocal<EpochMap> WORKER_ENGINES =
            ThreadLocal.withInitial(EpochMap::new);

    /** Set during SPacketChunkData.<init> when chunk is already light-populated (fixes L4). */
    private static final ThreadLocal<Boolean> SKIP_PACKET_LIGHT_FLUSH =
            ThreadLocal.withInitial(() -> Boolean.FALSE);

    /** Set during PublishManager.publishChunk around chunk.onLoad() for worker-lit chunks (fixes L5). */
    private static final ThreadLocal<Boolean> SKIP_ONLOAD_RELIGHT =
            ThreadLocal.withInitial(() -> Boolean.FALSE);

    // Lightweight lock-free diagnostics (Starlight/Alfheim parity telemetry)
    public static final java.util.concurrent.atomic.AtomicLong LIGHT_PASS_COUNT = new java.util.concurrent.atomic.AtomicLong();
    public static final java.util.concurrent.atomic.AtomicLong LIGHT_PASS_NANOS = new java.util.concurrent.atomic.AtomicLong();
    public static final java.util.concurrent.atomic.AtomicLong LIGHT_MAX_PASS_NANOS = new java.util.concurrent.atomic.AtomicLong();
    public static final java.util.concurrent.atomic.AtomicLong LIGHT_ERROR_COUNT = new java.util.concurrent.atomic.AtomicLong();
    public static final java.util.concurrent.atomic.AtomicLong LIGHT_POPULATED_TRUE = new java.util.concurrent.atomic.AtomicLong();
    public static final java.util.concurrent.atomic.AtomicLong LIGHT_POPULATED_FALSE = new java.util.concurrent.atomic.AtomicLong();
    public static final java.util.concurrent.atomic.AtomicLong LIGHT_FALLBACK_MAIN = new java.util.concurrent.atomic.AtomicLong();
    public static final java.util.concurrent.atomic.AtomicLong LIGHT_PACKET_SKIP_COUNT = new java.util.concurrent.atomic.AtomicLong();
    public static final java.util.concurrent.atomic.AtomicLong LIGHT_ONLOAD_SKIP_COUNT = new java.util.concurrent.atomic.AtomicLong();
    public static final java.util.concurrent.atomic.AtomicLong LIGHT_QUEUE_MAX_LEN = new java.util.concurrent.atomic.AtomicLong();
    public static final java.util.concurrent.atomic.AtomicLong LIGHT_QUEUE_WAIT_NANOS = new java.util.concurrent.atomic.AtomicLong();
    public static final java.util.concurrent.atomic.AtomicLong LIGHT_MAX_QUEUE_WAIT_NANOS = new java.util.concurrent.atomic.AtomicLong();
    public static final java.util.concurrent.atomic.AtomicLong LIGHT_LOCK_WAIT_NANOS = new java.util.concurrent.atomic.AtomicLong();
    public static final java.util.concurrent.atomic.AtomicLong LIGHT_MAX_LOCK_WAIT_NANOS = new java.util.concurrent.atomic.AtomicLong();
    public static final java.util.concurrent.atomic.AtomicLong LIGHT_EXT_DELTAS_QUEUED = new java.util.concurrent.atomic.AtomicLong();

    public static void recordQueueMaxLen(int size) {
        if (size > LIGHT_QUEUE_MAX_LEN.get()) {
            LIGHT_QUEUE_MAX_LEN.accumulateAndGet(size, Math::max);
        }
    }

    public static void recordLightLockWait(long nanos) {
        if (nanos > 0L) {
            LIGHT_LOCK_WAIT_NANOS.addAndGet(nanos);
            LIGHT_MAX_LOCK_WAIT_NANOS.accumulateAndGet(nanos, Math::max);
        }
    }

    public static void recordLightQueueWait(long nanos) {
        if (nanos > 0L) {
            LIGHT_QUEUE_WAIT_NANOS.addAndGet(nanos);
            LIGHT_MAX_QUEUE_WAIT_NANOS.accumulateAndGet(nanos, Math::max);
        }
    }

    public static void recordLightPass(long nanos, boolean lightPopulated) {
        LIGHT_PASS_COUNT.incrementAndGet();
        LIGHT_PASS_NANOS.addAndGet(nanos);
        LIGHT_MAX_PASS_NANOS.accumulateAndGet(nanos, Math::max);
        if (lightPopulated) {
            LIGHT_POPULATED_TRUE.incrementAndGet();
        } else {
            LIGHT_POPULATED_FALSE.incrementAndGet();
        }
    }

    private AlfheimThreadLocalLight() {
    }

    public static LightingEngine getForWorker(World world) {
        if (world == null) {
            return null;
        }
        EpochMap holder = WORKER_ENGINES.get();
        long curEpoch = WORLD_EPOCH.get();
        if (holder.epoch != curEpoch) {
            holder.engines.clear();
            holder.epoch = curEpoch;
        }
        LightingEngine engine = holder.engines.get(world);
        if (engine == null) {
            engine = new LightingEngine(world);
            Object access = engine;
            if (access instanceof IAlfheimEngineAccess) {
                ((IAlfheimEngineAccess) access).worldflow$markWorkerOwned();
            }
            holder.engines.put(world, engine);
        }
        return engine;
    }

    /**
     * Stencil-aware neighbor lookup used by Alfheim's ChunkMixin patches during off-thread
     * lighting so unpublished ProtoChunk neighbors are visible instead of returning null.
     */
    public static Chunk getChunkFast(World world, int cx, int cz) {
        if (world == null) {
            return null;
        }
        if (ThreadLocalWorldView.isGenerating()) {
            ProtoChunk local = ThreadLocalWorldView.getLocalProtoChunk(world, cx, cz);
            if (local != null && local.getChunk() != null) {
                return local.getChunk();
            }
            return PublishedChunkMirror.get(world, cx, cz);
        }
        return world.getChunkProvider().getLoadedChunk(cx, cz);
    }

    /**
     * Flushes both SKY and BLOCK queued light updates on the current worker's isolated
     * Alfheim {@link LightingEngine}. Fixes L1 (torches/lava/glowstone staying dark and
     * queued updates leaking onto subsequent chunks processed by the same worker thread).
     */
    public static void processAllForWorker(World world) {
        if (world == null) {
            return;
        }
        LightingEngine engine = getForWorker(world);
        if (engine == null) {
            return;
        }
        try {
            engine.processLightUpdatesForType(EnumSkyBlock.SKY);
            engine.processLightUpdatesForType(EnumSkyBlock.BLOCK);
        } catch (Throwable t) {
            LIGHT_ERROR_COUNT.incrementAndGet();
            throw t;
        } finally {
            clearQueuesForWorker(world);
        }
    }

    /** Clears all Alfheim-1.7 FIFO queues and resets {@code updating} on the worker engine. */
    public static void clearQueuesForWorker(World world) {
        if (world == null) {
            return;
        }
        EpochMap holder = WORKER_ENGINES.get();
        if (holder.epoch != WORLD_EPOCH.get()) {
            return;
        }
        Object access = holder.engines.get(world);
        if (access instanceof IAlfheimEngineAccess) {
            ((IAlfheimEngineAccess) access).worldflow$resetState();
        }
    }

    public static void setSkipPacketLightFlush(boolean skip) {
        SKIP_PACKET_LIGHT_FLUSH.set(skip ? Boolean.TRUE : Boolean.FALSE);
    }

    public static boolean consumeSkipPacketLightFlush() {
        if (Boolean.TRUE.equals(SKIP_PACKET_LIGHT_FLUSH.get())) {
            SKIP_PACKET_LIGHT_FLUSH.set(Boolean.FALSE);
            return true;
        }
        return false;
    }

    public static void setSkipOnLoadRelight(boolean skip) {
        SKIP_ONLOAD_RELIGHT.set(skip ? Boolean.TRUE : Boolean.FALSE);
    }

    public static boolean isSkipOnLoadRelight() {
        return Boolean.TRUE.equals(SKIP_ONLOAD_RELIGHT.get());
    }

    public static void clearAll() {
        WORLD_EPOCH.incrementAndGet();
        WORKER_ENGINES.remove();
    }

    public static void clearCurrentThread() {
        WORKER_ENGINES.remove();
    }
}
