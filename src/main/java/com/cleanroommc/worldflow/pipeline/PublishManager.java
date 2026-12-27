package com.cleanroommc.worldflow.pipeline;

import com.cleanroommc.worldflow.WorldFlow;
import com.cleanroommc.worldflow.cascade.staging.CascadeBlockBuffer;
import net.minecraft.server.management.PlayerChunkMapEntry;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.world.ChunkEvent;

import java.util.Iterator;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Manages thread handoff from generation worker threads to the main server tick thread.
 *
 * <p>Inserts completed chunks into {@code ChunkProviderServer.loadedChunks}, runs lighting,
 * flushes staged blocks from {@link CascadeBlockBuffer}, fires {@link ChunkEvent.Load},
 * and dispatches packets to waiting players via {@link PlayerChunkMapEntry}.</p>
 */
public class PublishManager {

    public static final PublishManager INSTANCE = new PublishManager();

    private static final long NORMAL_PUBLISH_BUDGET_NANOS = 4_000_000L;
    private static final long NORMAL_PUBLISH_MAX_PACKETS = 12L;
    private static final int NORMAL_MAX_LIGHT_RESEND_PACKETS = 8;
    public static final long NORMAL_MAX_TOTAL_PACKETS_PER_TICK = 16L;
    private static final long NORMAL_FLUSH_BUDGET_NANOS = 3_000_000L;
    private static final long NORMAL_FLUSH_BACKLOG_NANOS = 6_000_000L;
    private static final int HYGIENE_SLICE_SIZE = 256;
    private static final int HYGIENE_TICK_INTERVAL = 5;
    private static final long HYGIENE_BUDGET_NANOS = 500_000L;

    private final java.util.concurrent.ConcurrentHashMap<WorldServer, Queue<StatusHolder>> pendingPublishByWorld =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<WorldServer, Integer> teHygieneCursor =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final Queue<TePurge> tePurgeQueue = new ConcurrentLinkedQueue<>();
    private final java.util.concurrent.ConcurrentHashMap<WorldServer, Queue<Long>> pendingLight =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<WorldServer, java.util.Set<Long>> pendingLightSet =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<WorldServer, java.util.concurrent.ConcurrentHashMap<Long, Integer>> healAttempts =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<WorldServer, java.util.Set<Long>> warnedHealStuck =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<WorldServer, Queue<Long>> pendingUnload =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<WorldServer, java.util.concurrent.ConcurrentHashMap<Long, Integer>> pendingLightResend =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<WorldServer, java.util.Set<Long>> pendingFullChunkResend =
            new java.util.concurrent.ConcurrentHashMap<>();
    public final AtomicLong lightResendPackets = new AtomicLong(0);
    public final AtomicLong preSendLightApplied = new AtomicLong(0);
    public final AtomicLong totalChunksPublished = new AtomicLong(0);
    public final java.util.concurrent.atomic.AtomicLong nanosInsert = new java.util.concurrent.atomic.AtomicLong();
    public final java.util.concurrent.atomic.AtomicLong nanosFlush = new java.util.concurrent.atomic.AtomicLong();
    public final java.util.concurrent.atomic.AtomicLong nanosSanitize = new java.util.concurrent.atomic.AtomicLong();
    public final java.util.concurrent.atomic.AtomicLong nanosOnLoad = new java.util.concurrent.atomic.AtomicLong();
    public final java.util.concurrent.atomic.AtomicLong nanosEvents = new java.util.concurrent.atomic.AtomicLong();
    public final java.util.concurrent.atomic.AtomicLong nanosPlayer = new java.util.concurrent.atomic.AtomicLong();
    public final java.util.concurrent.atomic.AtomicLong publishCount = new java.util.concurrent.atomic.AtomicLong();
    public final AtomicLong totalLightNanos = new AtomicLong(0);
    public final AtomicLong totalLightCount = new AtomicLong(0);
    // Moonrise/C2ME parity diagnostics
    public final AtomicLong diskCheckCount = new AtomicLong(0);
    public final AtomicLong diskCheckNanos = new AtomicLong(0);
    public final AtomicLong diskCheckMaxNanos = new AtomicLong(0);
    public final AtomicLong pubTickCount = new AtomicLong(0);
    public final AtomicLong pubTickNanos = new AtomicLong(0);
    public final AtomicLong pubTickMaxNanos = new AtomicLong(0);
    public final AtomicLong maxPubNanos = new AtomicLong(0);
    public final AtomicLong packetsSentThisTick = new AtomicLong(0);
    public final AtomicLong maxPacketsPerTick = new AtomicLong(0);
    public final AtomicLong lateStagedTotal = new AtomicLong(0);
    public final AtomicLong teOrphanRemoved = new AtomicLong(0);
    public final AtomicLong teHygieneScanCount = new AtomicLong(0);
    public final AtomicLong teHygieneScanNanos = new AtomicLong(0);
    public final AtomicLong teHygieneRemoved = new AtomicLong(0);
    public volatile int lastLoadedTeCount = 0;
    // Frame-pacing & slow-path attribution counters
    public final AtomicLong pubHitTimeCap = new AtomicLong(0);
    public final AtomicLong pubHitPktCap = new AtomicLong(0);
    public final AtomicLong pubMaxQueueDepth = new AtomicLong(0);
    public final AtomicLong pubFlushTotalNanos = new AtomicLong(0);
    public final AtomicLong pubFlushMaxNanos = new AtomicLong(0);
    public final AtomicLong pubSortTotalNanos = new AtomicLong(0);
    public final AtomicLong hygieneTicksRun = new AtomicLong(0);
    public final AtomicLong hygieneMaxSliceNanos = new AtomicLong(0);
    public final AtomicLong fbLateStaged = new AtomicLong(0);
    public final AtomicLong fbLateDirty = new AtomicLong(0);

    public String snapshotPaceMetrics() {
        return String.format(java.util.Locale.ROOT,
                "Pace=[capT=%d capP=%d qMax=%d sortMs=%.1f flushMs=%.1f/max=%.2f fbLate=(stg=%d,dirty=%d) hygTicks=%d hygMax=%.2fms]",
                this.pubHitTimeCap.get(), this.pubHitPktCap.get(), this.pubMaxQueueDepth.get(),
                this.pubSortTotalNanos.get() / 1_000_000.0,
                this.pubFlushTotalNanos.get() / 1_000_000.0, this.pubFlushMaxNanos.get() / 1_000_000.0,
                this.fbLateStaged.get(), this.fbLateDirty.get(),
                this.hygieneTicksRun.get(), this.hygieneMaxSliceNanos.get() / 1_000_000.0);
    }

    public void recordDiskExistenceCheck(long nanos) {
        this.diskCheckCount.incrementAndGet();
        if (nanos > 0L) {
            this.diskCheckNanos.addAndGet(nanos);
            this.diskCheckMaxNanos.accumulateAndGet(nanos, Math::max);
        }
    }

    public int getPendingLightCount() {
        int total = 0;
        for (Queue<Long> q : this.pendingLight.values()) {
            if (q != null) total += q.size();
        }
        return total;
    }

    public int getPendingUnloadCount() {
        int total = 0;
        for (Queue<Long> q : this.pendingUnload.values()) {
            if (q != null) total += q.size();
        }
        return total;
    }

    private static final class TePurge {
        final WorldServer world;
        final net.minecraft.util.math.BlockPos pos;

        TePurge(WorldServer world, net.minecraft.util.math.BlockPos pos) {
            this.world = world;
            this.pos = pos;
        }
    }

    /** Worker threads cannot touch World.loadedTileEntityList; queue the removal for the tick thread. */
    public void enqueueTileEntityPurge(WorldServer world, net.minecraft.util.math.BlockPos pos) {
        if (world != null && pos != null && this.tePurgeQueue.size() < 4096) {
            this.tePurgeQueue.add(new TePurge(world, pos));
        }
    }

    private void drainTileEntityPurges() {
        java.util.HashMap<WorldServer, java.util.HashSet<net.minecraft.util.math.BlockPos>> byWorld = null;
        TePurge purge;
        int budget = 256;
        while (budget-- > 0 && (purge = this.tePurgeQueue.poll()) != null) {
            if (byWorld == null) byWorld = new java.util.HashMap<>();
            byWorld.computeIfAbsent(purge.world, w -> new java.util.HashSet<>()).add(purge.pos);
        }
        if (byWorld == null) return;
        for (java.util.Map.Entry<WorldServer, java.util.HashSet<net.minecraft.util.math.BlockPos>> e : byWorld.entrySet()) {
            final java.util.HashSet<net.minecraft.util.math.BlockPos> positions = e.getValue();
            try {
                e.getKey().loadedTileEntityList.removeIf(te -> te != null && positions.contains(te.getPos()));
            } catch (Throwable ignored) {
            }
        }
    }

    private PublishManager() {
    }

    public void enqueueReady(StatusHolder holder) {
        if (holder != null && holder.getWorld() != null && holder.markInPublishQueue()) {
            this.pendingPublishByWorld
                    .computeIfAbsent(holder.getWorld(), w -> new ConcurrentLinkedQueue<>())
                    .add(holder);
        }
    }

    private Queue<StatusHolder> publishQueue(WorldServer world) {
        return this.pendingPublishByWorld.get(world);
    }

    public boolean isPending(StatusHolder holder) {
        return holder != null && holder.isInPublishQueue();
    }

    /**
     * Called on the server tick thread at the beginning of each tick for each WorldServer.
     * Processes ready chunks up to maxBudget per tick to guarantee 0 tick lag.
     */
    public int tick(WorldServer world, int maxBudget) {
        long tickStart = System.nanoTime();
        this.packetsSentThisTick.set(0L);
        try {
            return tickInner(world, maxBudget);
        } finally {
            long dur = System.nanoTime() - tickStart;
            this.pubTickCount.incrementAndGet();
            this.pubTickNanos.addAndGet(dur);
            this.pubTickMaxNanos.accumulateAndGet(dur, Math::max);
            long sent = this.packetsSentThisTick.get();
            if (sent > 0L) {
                this.maxPacketsPerTick.accumulateAndGet(sent, Math::max);
            }
        }
    }

    private int tickInner(WorldServer world, int maxBudget) {
        boolean uncapped = maxBudget >= 1_000_000;
        CascadeBlockBuffer.INSTANCE.flushStagedEntitiesForLoadedChunks(world);
        com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView.applyPendingLightDeltas(world);
        drainLightResends(world, uncapped);
        drainFullChunkResends(world, uncapped);
        drainTileEntityPurges();
        int stagerPend = com.cleanroommc.worldflow.pipeline.structure.StructureNbtStager.pending();
        com.cleanroommc.worldflow.pipeline.structure.StructureNbtStager.drain(stagerPend > 4096 ? 512 : 128);
        processPendingLights(world, 32, uncapped);
        GenerationScheduler.getInstance().sweepPublishableIfDirty(world);
        if ((++this.autoWorkerTicks % 20) == 0) {
            GenerationWorkerPool.getInstance().refreshAutoWorkerCount();
        }
        Queue<StatusHolder> queue = publishQueue(world);
        if (queue == null || queue.isEmpty()) {
            return 0;
        }

        int publishedCount = 0;
        long pubLoopStart = System.nanoTime();
        int dim = world.provider != null ? world.provider.getDimension() : 0;
        long effectivePubBudgetNs = SpawnBurstCoordinator.INSTANCE.getPublishBudgetNanos(dim, NORMAL_PUBLISH_BUDGET_NANOS);
        long effectiveMaxPkts = SpawnBurstCoordinator.INSTANCE.getMaxPacketsPerTick(dim, NORMAL_MAX_TOTAL_PACKETS_PER_TICK);
        boolean burstActive = SpawnBurstCoordinator.INSTANCE.isBurstActive(dim);
        if (!uncapped && (burstActive || (!world.playerEntities.isEmpty() && queue.size() > 8))) {
            long sortStart = System.nanoTime();
            java.util.ArrayList<StatusHolder> pending = SORT_HOLDER_SCRATCH.get();
            pending.clear();
            StatusHolder h;
            while ((h = queue.poll()) != null) {
                h.clearInPublishQueue();
                if (h.getWorld() == world) {
                    pending.add(h);
                }
            }
            this.pubMaxQueueDepth.accumulateAndGet(pending.size(), Math::max);
            if (burstActive) {
                sortHoldersByBurstRing(dim, pending);
            } else {
                sortHoldersByPlayerDist(world, pending);
            }
            this.pubSortTotalNanos.addAndGet(System.nanoTime() - sortStart);
            int i = 0;
            for (; i < pending.size() && publishedCount < maxBudget; i++) {
                if (publishedCount > 0) {
                    if (System.nanoTime() - pubLoopStart >= effectivePubBudgetNs) {
                        this.pubHitTimeCap.incrementAndGet();
                        break;
                    }
                    if (this.packetsSentThisTick.get() >= effectiveMaxPkts) {
                        this.pubHitPktCap.incrementAndGet();
                        break;
                    }
                }
                publishChunk(world, pending.get(i));
                publishedCount++;
            }
            for (; i < pending.size(); i++) {
                StatusHolder rem = pending.get(i);
                if (rem.markInPublishQueue()) {
                    queue.add(rem);
                }
            }
            pending.clear();
        } else {
            int polled = 0;
            int scanBudget = uncapped ? Integer.MAX_VALUE : Math.max(256, maxBudget * 4);
            while (publishedCount < maxBudget && polled++ < scanBudget) {
                if (!uncapped && publishedCount > 0) {
                    if (System.nanoTime() - pubLoopStart >= effectivePubBudgetNs) {
                        this.pubHitTimeCap.incrementAndGet();
                        break;
                    }
                    if (this.packetsSentThisTick.get() >= effectiveMaxPkts) {
                        this.pubHitPktCap.incrementAndGet();
                        break;
                    }
                }
                StatusHolder holder = queue.poll();
                if (holder == null) {
                    break;
                }
                holder.clearInPublishQueue();
                if (holder.getWorld() != world) {
                    continue;
                }
                publishChunk(world, holder);
                publishedCount++;
            }
        }
        // Same-tick admission refill: immediately promote newly freed window slots instead of
        // idling until the next PlayerChunkMap providePlayerChunk tick.
        if (publishedCount > 0) {
            GenerationScheduler.getInstance().drainPendingRequests();
        }

        // Cross-chunk writes aimed at already-published chunks are staged; apply them
        // here within a strict per-tick budget so the main thread never stalls.
        boolean backlog = CascadeBlockBuffer.INSTANCE.getCurrentlyStagedCount() > 32_768;
        long flushBudgetNs = uncapped
                ? (backlog ? 16_000_000L : 6_000_000L)
                : (backlog ? NORMAL_FLUSH_BACKLOG_NANOS : NORMAL_FLUSH_BUDGET_NANOS);
        long flushStart = System.nanoTime();
        CascadeBlockBuffer.INSTANCE.flushAll(world, flushBudgetNs);
        long flushDur = System.nanoTime() - flushStart;
        this.pubFlushTotalNanos.addAndGet(flushDur);
        this.pubFlushMaxNanos.accumulateAndGet(flushDur, Math::max);
        if (!GenerationScheduler.getInstance().hasActiveFeatureWriters()) {
            CascadeBlockBuffer.INSTANCE.flushStagedTicksForLoadedChunks(world);
            CascadeBlockBuffer.INSTANCE.flushStagedEntitiesForLoadedChunks(world);
        }

        // Explicit unload-candidate queue instead of scanning every loadedChunks entry:
        // ChunkProviderServer.getLoadedChunk() clears unloadQueued when feature workers touch
        // a published neighbour, so re-queue only the bounded candidate set.
        if (world.playerEntities.isEmpty()) {
            Queue<Long> uq = this.pendingUnload.get(world);
            if (uq != null && !uq.isEmpty()) {
                java.util.Set<Long> protectedKeys = GenerationScheduler.getInstance().getProtectedChunkKeys(
                        world.provider != null ? world.provider.getDimension() : 0);
                int budget = 64;
                while (budget-- > 0) {
                    Long keyObj = uq.poll();
                    if (keyObj == null) break;
                    long key = keyObj;
                    int cx = (int) key;
                    int cz = (int) (key >> 32);
                    Chunk loaded = world.getChunkProvider().getLoadedChunk(cx, cz);
                    if (loaded == null) continue;
                    if (protectedKeys.contains(key)) {
                        uq.add(keyObj);
                        continue;
                    }
                    com.google.common.collect.ImmutableSetMultimap<ChunkPos, net.minecraftforge.common.ForgeChunkManager.Ticket> persistent =
                            net.minecraftforge.common.ForgeChunkManager.getPersistentChunksFor(world);
                    if (!persistent.isEmpty() && persistent.containsKey(new ChunkPos(cx, cz))) {
                        uq.add(keyObj);
                        continue;
                    }
                    world.getChunkProvider().queueUnload(loaded);
                    uq.add(keyObj);
                }
            }
        }

        return publishedCount;
    }

    public void publishChunk(WorldServer world, StatusHolder holder) {
        if (holder == null || holder.getWorld() != world || holder.isDone()) {
            return;
        }

        // Strictly enforce main-thread execution for all world mutations and event dispatches
        if (!world.isCallingFromMinecraftThread()) {
            if (holder.markPublishEnqueued()) {
                enqueueReady(holder);
            }
            return;
        }

        long key = holder.getChunkKey();
        int cx = holder.getPos().x;
        int cz = holder.getPos().z;
        long pubStartNanos = System.nanoTime();
        holder.resetPublishEnqueued();
        com.cleanroommc.worldflow.debug.WorldFlowTrace.log("PUB_START", "x", cx, "z", cz,
                "dim", world.provider.getDimension(), "orderSeq", holder.getOrderSeq(),
                "fullOrder", holder.getFullOrder(), "planOrder", holder.getPlanOrder(), "priorityScore", holder.getPriorityScore());

        // 1. Invalidation / Supersede Check: Check if already loaded in RAM
        Chunk existing = world.getChunkProvider().getLoadedChunk(cx, cz);
        if (existing != null) {
            // Live chunk already present — drop stale proto to prevent ghost chunks / overwrite
            com.cleanroommc.worldflow.debug.WorldFlowTrace.log("PUB_SUPERSEDED", "x", cx, "z", cz,
                    "orderSeq", holder.getOrderSeq(), "fullOrder", holder.getFullOrder());
            holder.setCurrentStatus(ChunkStatus.FULL);
            holder.setOwnDecorationDone(true);
            GenerationScheduler.getInstance().notifyPhaseDependents(holder);
            holder.getCarversFuture().complete(existing);
            holder.getFeaturesDoneFuture().complete(existing);
            holder.getWorkerDoneFuture().complete(existing);
            holder.getFuture().complete(existing);
            GenerationScheduler.getInstance().onChunkPublished(world, holder);
            GenerationScheduler.getInstance().removeInFlight(world, key, holder);
            GenerationScheduler.getInstance().notifyNeighboursOfCompletion(world, cx, cz);
            SpawnBurstCoordinator.INSTANCE.onChunkPublished(DimChunkKey.dimOf(world), cx, cz);
            return;
        }

        ProtoChunk proto = holder.getProtoChunk();
        Chunk chunk = proto.getChunk();
        if (chunk == null) {
            chunk = new Chunk(world, cx, cz);
            proto.setUnderlyingChunk(chunk);
        }
        java.util.concurrent.locks.ReentrantLock chunkLock = chunk instanceof IWorldFlowChunk
                ? ((IWorldFlowChunk) chunk).worldflow$chunkLock() : null;
        boolean publishLocked = false;
        if (chunkLock != null) {
            chunkLock.lock();
            publishLocked = true;
        }
        boolean packetDirty = false;
        long pubInsNs = 0L, pubFlushNs = 0L, pubSanNs = 0L, pubOnLoadNs = 0L, pubPlNs = 0L;
        try {
            long tPhase = System.nanoTime();
            // Close the write window while holding the chunk lock. Any worker that
            // passed the fast published check before this point will re-check after
            // acquiring the lock and stage its write instead of mutating the chunk.
            if (chunk instanceof IWorldFlowChunk) {
                ((IWorldFlowChunk) chunk).worldflow$setPublished(true);
            }

            // 2. Insert into live loadedChunks map (server thread only; no monitor needed).
            world.getChunkProvider().loadedChunks.put(key, chunk);
            pubInsNs = System.nanoTime() - tPhase;
            this.nanosInsert.addAndGet(pubInsNs);

            // 3. Flush any staged blocks that were waiting for this chunk.
            tPhase = System.nanoTime();
            long publishLimit = Math.min(holder.getOrderSeq() + 1L,
                    GenerationScheduler.getInstance().minActiveFeatureOrder());
            int lateStagedFlushed = proto.flushStagedBlocksBefore(world, publishLimit);
            if (lateStagedFlushed > 0) {
                this.lateStagedTotal.addAndGet(lateStagedFlushed);
            }
            pubFlushNs = System.nanoTime() - tPhase;
            this.nanosFlush.addAndGet(pubFlushNs);

            // 3b. Tile-entity atomicity before onLoad registers TEs into World lists.
            tPhase = System.nanoTime();
            sanitizeTileEntities(world, chunk);
            pubSanNs = System.nanoTime() - tPhase;
            this.nanosSanitize.addAndGet(pubSanNs);
            if (chunk instanceof IWorldFlowChunk) {
                packetDirty = ((IWorldFlowChunk) chunk).worldflow$isPacketDirty();
            }

            // ChunkFingerprint SHA-256 is computed off-thread in GenerationScheduler.finishFeatureStage()
            // so publishing stays minimal on the main server thread even when tracing is enabled.

            // Fixes L5: skip Alfheim's 16 synchronous main-thread boundary relight scans on
            // chunks already lit on workers. When lit against incomplete outer-edge neighbors,
            // defer a targeted border self-heal until neighboring chunks arrive.
            boolean workerLit = chunk.isLightPopulated();
            boolean completeLit = workerLit && holder.wasLitWithCompleteNeighbours();
            if (workerLit) {
                com.cleanroommc.worldflow.pipeline.lighting.AlfheimThreadLocalLight.setSkipOnLoadRelight(true);
            }
            tPhase = System.nanoTime();
            try {
                chunk.onLoad();
            } finally {
                if (workerLit) {
                    com.cleanroommc.worldflow.pipeline.lighting.AlfheimThreadLocalLight.setSkipOnLoadRelight(false);
                }
            }
            pubOnLoadNs = System.nanoTime() - tPhase;
            this.nanosOnLoad.addAndGet(pubOnLoadNs);
            if (workerLit && !completeLit) {
                enqueueSelfHeal(world, cx, cz);
            }

            if (publishLocked) {
                chunkLock.unlock();
                publishLocked = false;
            }

            // 4. Lighting is computed off-thread in finishFeatureStage()/executeLightStage().
            //    Only a rare failed worker light falls back to the main-thread queue.
            boolean skipLight = com.cleanroommc.worldflow.config.ModConfig.CONCURRENCY != null
                    && com.cleanroommc.worldflow.config.ModConfig.CONCURRENCY.skipPublishLighting;
            if (!skipLight && !chunk.isLightPopulated()) {
                com.cleanroommc.worldflow.pipeline.lighting.AlfheimThreadLocalLight.LIGHT_FALLBACK_MAIN.incrementAndGet();
                scheduleLight(world, cx, cz, chunk);
            }
            if (chunk.isTerrainPopulated() && chunk.isLightPopulated() && chunk instanceof IWorldFlowChunk) {
                ((IWorldFlowChunk) chunk).worldflow$setTicked(true);
            }

            // 5. PopulateChunkEvent.Post is fired by the generator itself at the stock point
            //    (inside generator.populate / OTG ObjectSpawner). Chunk.onLoad() above posts
            //    ChunkEvent.Load exactly once; never post either again here.
            tPhase = System.nanoTime();
            this.nanosEvents.addAndGet(System.nanoTime() - tPhase);

            // 5b. Preserve worker pre-encoded SPacketChunkData when possible: if a clean
            //     pre-encoded packet is ready, send it immediately and let the paced
            //     drainLightResends() patch any pending cross-chunk light deltas on the
            //     client within 1 tick instead of throwing away ~20% of async packets.
            boolean cfgAsync = com.cleanroommc.worldflow.config.ModConfig.CONCURRENCY == null
                    || com.cleanroommc.worldflow.config.ModConfig.CONCURRENCY.enableAsyncChunkSend;
            net.minecraft.network.play.server.SPacketChunkData preEncoded = holder.takePreEncodedPacket();
            boolean canSendPreEncoded = preEncoded != null && !packetDirty && lateStagedFlushed == 0 && cfgAsync;
            if (!canSendPreEncoded
                    && com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView.applyPendingLightDeltasBeforeSend(world, chunk)) {
                packetDirty = true;
                this.preSendLightApplied.incrementAndGet();
            }

            tPhase = System.nanoTime();
            // 6. Update PlayerChunkMapEntry and send packet to waiting players (prefer worker pre-encoded packet).
            PlayerChunkMapEntry entry = world.getPlayerChunkMap().getEntry(cx, cz);
            if (entry != null) {
                if (entry instanceof IPlayerChunkMapEntry) {
                    ((IPlayerChunkMapEntry) entry).worldflow$setChunk(chunk);
                }
                if (entry.getChunk() != null) {
                    boolean usePreEncoded = canSendPreEncoded && !packetDirty;
                    if (usePreEncoded && entry instanceof IPlayerChunkMapEntry) {
                        if (((IPlayerChunkMapEntry) entry).worldflow$sendPreEncoded(preEncoded)) {
                            com.cleanroommc.worldflow.pipeline.net.AsyncChunkPacketBuilder.SENT_COUNT.incrementAndGet();
                            this.packetsSentThisTick.incrementAndGet();
                        } else {
                            com.cleanroommc.worldflow.pipeline.net.AsyncChunkPacketBuilder.FALLBACK_NULL_COUNT.incrementAndGet();
                            entry.sendToPlayers();
                            this.packetsSentThisTick.incrementAndGet();
                        }
                    } else {
                        if ((lateStagedFlushed > 0 || packetDirty) && preEncoded != null) {
                            com.cleanroommc.worldflow.pipeline.net.AsyncChunkPacketBuilder.FALLBACK_LATE_STAGED_COUNT.incrementAndGet();
                            if (lateStagedFlushed > 0) this.fbLateStaged.incrementAndGet();
                            if (packetDirty) this.fbLateDirty.incrementAndGet();
                        } else if (preEncoded == null && cfgAsync && holder.isPlayerRequested()) {
                            com.cleanroommc.worldflow.pipeline.net.AsyncChunkPacketBuilder.FALLBACK_NULL_COUNT.incrementAndGet();
                        }
                        entry.sendToPlayers();
                        this.packetsSentThisTick.incrementAndGet();
                    }
                }
            } else if (!holder.isPlayerRequested()) {
                // Batch/pregen publish: immediately release the live chunk after its
                // payload is committed. This keeps loadedChunks and entity lists bounded.
                com.google.common.collect.ImmutableSetMultimap<ChunkPos, net.minecraftforge.common.ForgeChunkManager.Ticket> persistent =
                        net.minecraftforge.common.ForgeChunkManager.getPersistentChunksFor(world);
                boolean hasForgeTicket = !persistent.isEmpty() && persistent.containsKey(holder.getPos());
                if (!hasForgeTicket) {
                    world.getChunkProvider().queueUnload(chunk);
                    trackUnloadCandidate(world, key);
                }
            } else if (holder.isPlayerRequested() && !holder.isSkipGhostCleanup()) {
                com.google.common.collect.ImmutableSetMultimap<ChunkPos, net.minecraftforge.common.ForgeChunkManager.Ticket> persistent =
                        net.minecraftforge.common.ForgeChunkManager.getPersistentChunksFor(world);
                boolean hasForgeTicket = !persistent.isEmpty() && persistent.containsKey(holder.getPos());
                if (!hasForgeTicket) {
                    world.getChunkProvider().queueUnload(chunk);
                    trackUnloadCandidate(world, key);
                }
            }
            if (entry == null && holder.isPlayerRequested()) {
                com.cleanroommc.worldflow.debug.WorldFlowTrace.log("PUB_NO_ENTRY", "x", cx, "z", cz,
                        "dim", world.provider.getDimension(), "orderSeq", holder.getOrderSeq());
            }
            pubPlNs = System.nanoTime() - tPhase;
            this.nanosPlayer.addAndGet(pubPlNs);
            long totalPubNs = System.nanoTime() - pubStartNanos;
            if (totalPubNs >= 50_000_000L && com.cleanroommc.worldflow.debug.WorldFlowTrace.isEnabled()) {
                int entCount = 0;
                java.util.HashMap<String, Integer> entHist = new java.util.HashMap<>();
                if (chunk.getEntityLists() != null) {
                    for (int ei = 0; ei < chunk.getEntityLists().length; ei++) {
                        java.util.Collection<?> list = chunk.getEntityLists()[ei];
                        entCount += list.size();
                        for (Object o : list) {
                            if (o != null) {
                                entHist.merge(o.getClass().getSimpleName(), 1, Integer::sum);
                            }
                        }
                    }
                }
                int teCount = chunk.getTileEntityMap() != null ? chunk.getTileEntityMap().size() : 0;
                java.util.HashMap<String, Integer> teHist = new java.util.HashMap<>();
                if (chunk.getTileEntityMap() != null) {
                    for (net.minecraft.tileentity.TileEntity te : chunk.getTileEntityMap().values()) {
                        if (te != null) {
                            teHist.merge(te.getClass().getSimpleName(), 1, Integer::sum);
                        }
                    }
                }
                WorldFlow.LOGGER.warn(String.format(java.util.Locale.ROOT,
                        "[WF-SLOW-PUB] dim=%d chunk=[%d, %d] total=%.1fms (ins=%.1f flush=%.1f san=%.1f onLoad=%.1f send=%.1f) dirty=%b lateStg=%d te=%d(%s) ent=%d(%s) tPop=%b lPop=%b",
                        world.provider != null ? world.provider.getDimension() : 0, cx, cz,
                        totalPubNs / 1_000_000.0, pubInsNs / 1_000_000.0, pubFlushNs / 1_000_000.0,
                        pubSanNs / 1_000_000.0, pubOnLoadNs / 1_000_000.0, pubPlNs / 1_000_000.0,
                        packetDirty, lateStagedFlushed, teCount, formatTopHistogram(teHist, 3),
                        entCount, formatTopHistogram(entHist, 3),
                        chunk.isTerrainPopulated(), chunk.isLightPopulated()));
            }
            if (com.cleanroommc.worldflow.debug.WorldFlowTrace.isEnabled()) {
                com.cleanroommc.worldflow.debug.WorldFlowTrace.log("PUB_END", "x", cx, "z", cz,
                        "dim", world.provider.getDimension(), "orderSeq", holder.getOrderSeq(),
                        "fullOrder", holder.getFullOrder(), "durationNs", System.nanoTime() - pubStartNanos,
                        "blocksSections", chunk.getBlockStorageArray() != null ? chunk.getBlockStorageArray().length : -1,
                        "tileEntities", chunk.getTileEntityMap() != null ? chunk.getTileEntityMap().size() : -1,
                        "entities", chunk.getEntityLists() != null ? java.util.Arrays.toString(chunk.getEntityLists()) : "null");
            }
        } catch (Throwable t) {
            com.cleanroommc.worldflow.debug.WorldFlowTrace.log("PUB_ERROR", "x", cx, "z", cz, "err", t);
            WorldFlow.LOGGER.error("[WorldFlow] Error publishing chunk [{}, {}]", cx, cz, t);
        } finally {
            if (publishLocked) {
                chunkLock.unlock();
            }
            // 7. Complete status and future guaranteed
            proto.clearCrossChunkWinners();
            if (chunk instanceof IWorldFlowChunk) {
                ((IWorldFlowChunk) chunk).worldflow$setGenPath(IWorldFlowChunk.GenPath.PIPELINE);
                ((IWorldFlowChunk) chunk).worldflow$setPublished(true);
            }
            GenerationScheduler.getInstance().totalChunksPipeline.incrementAndGet();
            holder.setCurrentStatus(ChunkStatus.FULL);
            holder.setOwnDecorationDone(true);
            holder.getCarversFuture().complete(chunk);
            holder.getFeaturesDoneFuture().complete(chunk);
            holder.getWorkerDoneFuture().complete(chunk);
            holder.getFuture().complete(chunk);
            this.totalChunksPublished.incrementAndGet();
            this.publishCount.incrementAndGet();
            this.maxPubNanos.accumulateAndGet(System.nanoTime() - pubStartNanos, Math::max);
            // Keep the carver cache entry: neighbour chunks still need this terrain for their
            // decoration. Evicting it on publish forced neighbours to regenerate base terrain.
            GenerationScheduler.getInstance().checkLogMetrics();

            // 8. Release the target-stencil reference before removing the holder.
            GenerationScheduler.getInstance().onChunkPublished(world, holder);
            GenerationScheduler.getInstance().removeInFlight(world, key, holder);
            GenerationScheduler.getInstance().notifyNeighboursOfCompletion(world, cx, cz);
            SpawnBurstCoordinator.INSTANCE.onChunkPublished(DimChunkKey.dimOf(world), cx, cz);
            // 9. Self-heal any loaded 3x3 neighbor left unpopulated/unlit by vanilla provideChunk
            // (which otherwise never gets sent to clients and poisons Actinium's ChunkTracker(1)
            // into hiding a 3x3 hole around it).
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    if (dx == 0 && dz == 0) continue;
                    int nx = cx + dx;
                    int nz = cz + dz;
                    Chunk neighbor = world.getChunkProvider().getLoadedChunk(nx, nz);
                    if (neighbor != null && (!neighbor.isTerrainPopulated() || !neighbor.isLightPopulated())) {
                        enqueueSelfHeal(world, nx, nz);
                    }
                }
            }
        }
    }

    public void trackUnloadCandidate(WorldServer world, long chunkKey) {
        if (world == null) return;
        Queue<Long> q = this.pendingUnload.computeIfAbsent(world, w -> new ConcurrentLinkedQueue<>());
        // Bound duplicates: queue entries are one per published target chunk.
        if (q.size() < 4096) {
            q.add(chunkKey);
        }
    }

    public void enqueueLightResend(WorldServer world, int cx, int cz, int dirtySectionMask) {
        if (world == null || dirtySectionMask == 0) {
            return;
        }
        int mask = dirtySectionMask & 0xFFFF;
        if (mask == 0) {
            return;
        }
        long key = ChunkPos.asLong(cx, cz);
        this.pendingLightResend
                .computeIfAbsent(world, w -> new java.util.concurrent.ConcurrentHashMap<>())
                .merge(key, mask, (a, b) -> a | b);
    }

    public void enqueueFullChunkResend(WorldServer world, int cx, int cz) {
        if (world == null) {
            return;
        }
        this.pendingFullChunkResend
                .computeIfAbsent(world, w -> java.util.concurrent.ConcurrentHashMap.newKeySet())
                .add(ChunkPos.asLong(cx, cz));
    }

    private void drainFullChunkResends(WorldServer world, boolean uncapped) {
        java.util.Set<Long> set = this.pendingFullChunkResend.get(world);
        if (set == null || set.isEmpty()) {
            return;
        }
        long deadlineNanos = uncapped ? Long.MAX_VALUE : System.nanoTime() + 2_000_000L;
        java.util.Iterator<Long> it = set.iterator();
        int sent = 0;
        while (it.hasNext() && (uncapped || sent < 4)) {
            if (!uncapped && (this.packetsSentThisTick.get() >= NORMAL_MAX_TOTAL_PACKETS_PER_TICK
                    || System.nanoTime() >= deadlineNanos)) {
                break;
            }
            Long key = it.next();
            it.remove();
            if (key == null) continue;
            int cx = (int) key.longValue();
            int cz = (int) (key.longValue() >> 32);
            Chunk chunk = world.getChunkProvider().getLoadedChunk(cx, cz);
            if (chunk == null) continue;
            PlayerChunkMapEntry entry = world.getPlayerChunkMap().getEntry(cx, cz);
            if (entry != null && entry.isSentToPlayers()) {
                com.cleanroommc.worldflow.pipeline.lighting.AlfheimThreadLocalLight.setSkipPacketLightFlush(true);
                try {
                    entry.sendPacket(new net.minecraft.network.play.server.SPacketChunkData(chunk, 65535));
                    this.packetsSentThisTick.incrementAndGet();
                    sent++;
                } finally {
                    com.cleanroommc.worldflow.pipeline.lighting.AlfheimThreadLocalLight.setSkipPacketLightFlush(false);
                }
            }
        }
    }

    private void drainLightResends(WorldServer world, boolean uncapped) {
        java.util.concurrent.ConcurrentHashMap<Long, Integer> map = this.pendingLightResend.get(world);
        if (map == null || map.isEmpty()) {
            return;
        }
        long deadlineNanos = uncapped ? Long.MAX_VALUE : System.nanoTime() + 2_000_000L; // Hard 2ms/tick client resend budget.
        int sentResends = 0;
        java.util.ArrayList<Long> keys = new java.util.ArrayList<>(map.keySet());
        if (!world.playerEntities.isEmpty() && keys.size() > 16) {
            sortChunkKeysByPlayerDist(world, keys);
        }
        for (int i = 0; i < keys.size(); i++) {
            if (!uncapped && (sentResends >= NORMAL_MAX_LIGHT_RESEND_PACKETS
                    || this.packetsSentThisTick.get() >= NORMAL_MAX_TOTAL_PACKETS_PER_TICK
                    || System.nanoTime() >= deadlineNanos)) {
                break;
            }
            Long key = keys.get(i);
            Integer maskObj = map.remove(key);
            if (maskObj == null || maskObj == 0) {
                continue;
            }
            int cx = (int) key.longValue();
            int cz = (int) (key.longValue() >> 32);
            PlayerChunkMapEntry entry = world.getPlayerChunkMap().getEntry(cx, cz);
            if (entry instanceof IPlayerChunkMapEntry && ((IPlayerChunkMapEntry) entry).worldflow$sendLightUpdate(maskObj)) {
                this.lightResendPackets.incrementAndGet();
                this.packetsSentThisTick.incrementAndGet();
                sentResends++;
            }
        }
    }

    private static final ThreadLocal<java.util.ArrayList<StatusHolder>> SORT_HOLDER_SCRATCH =
            ThreadLocal.withInitial(() -> new java.util.ArrayList<>(64));
    private static final ThreadLocal<java.util.ArrayList<StatusHolder>> SORT_HOLDER_TMP =
            ThreadLocal.withInitial(() -> new java.util.ArrayList<>(64));

    private static void sortHoldersByBurstRing(int dim, java.util.ArrayList<StatusHolder> list) {
        int n = list.size();
        if (n <= 1) {
            return;
        }
        int[] center = SpawnBurstCoordinator.INSTANCE.getActiveCenter(dim);
        if (center == null) {
            return;
        }
        int cx0 = center[0];
        int cz0 = center[1];
        int rMax = center[2];
        long[] scored = new long[n];
        for (int i = 0; i < n; i++) {
            StatusHolder h = list.get(i);
            int dx = h.getPos().x - cx0;
            int dz = h.getPos().z - cz0;
            int ring = Math.max(Math.abs(dx), Math.abs(dz));
            int distSq = dx * dx + dz * dz;
            // Pack (outsideFlag, ring, distSq) into upper 32 bits for exact ascending radial order.
            int rank = (ring <= rMax) ? ((ring << 16) | Math.min(0xFFFF, distSq)) : (0x40000000 | Math.min(0x3FFFFFFF, distSq));
            scored[i] = (((long) rank) << 32) | (i & 0xFFFFFFFFL);
        }
        java.util.Arrays.sort(scored);
        java.util.ArrayList<StatusHolder> tmp = SORT_HOLDER_TMP.get();
        tmp.clear();
        for (int i = 0; i < n; i++) {
            tmp.add(list.get((int) scored[i]));
        }
        list.clear();
        list.addAll(tmp);
        tmp.clear();
    }

    private static void sortHoldersByPlayerDist(WorldServer world, java.util.ArrayList<StatusHolder> list) {
        int n = list.size();
        if (n <= 1) {
            return;
        }
        int pCount = world.playerEntities.size();
        int[] pxs = new int[pCount];
        int[] pzs = new int[pCount];
        int validPlayers = 0;
        for (int i = 0; i < pCount; i++) {
            net.minecraft.entity.player.EntityPlayer p = world.playerEntities.get(i);
            if (p != null) {
                pxs[validPlayers] = ((int) Math.floor(p.posX)) >> 4;
                pzs[validPlayers] = ((int) Math.floor(p.posZ)) >> 4;
                validPlayers++;
            }
        }
        if (validPlayers == 0) {
            return;
        }
        long[] scored = new long[n];
        for (int i = 0; i < n; i++) {
            long ck = list.get(i).getChunkKey();
            int dist = minDistSqPrecomputed(ck, pxs, pzs, validPlayers);
            scored[i] = (((long) dist) << 32) | (i & 0xFFFFFFFFL);
        }
        java.util.Arrays.sort(scored);
        java.util.ArrayList<StatusHolder> tmp = SORT_HOLDER_TMP.get();
        tmp.clear();
        for (int i = 0; i < n; i++) {
            tmp.add(list.get((int) scored[i]));
        }
        list.clear();
        list.addAll(tmp);
        tmp.clear();
    }

    private static void sortChunkKeysByPlayerDist(WorldServer world, java.util.ArrayList<Long> keys) {
        int n = keys.size();
        if (n <= 1) {
            return;
        }
        int pCount = world.playerEntities.size();
        int[] pxs = new int[pCount];
        int[] pzs = new int[pCount];
        int validPlayers = 0;
        for (int i = 0; i < pCount; i++) {
            net.minecraft.entity.player.EntityPlayer p = world.playerEntities.get(i);
            if (p != null) {
                pxs[validPlayers] = ((int) Math.floor(p.posX)) >> 4;
                pzs[validPlayers] = ((int) Math.floor(p.posZ)) >> 4;
                validPlayers++;
            }
        }
        if (validPlayers == 0) {
            return;
        }
        long[] scored = new long[n];
        for (int i = 0; i < n; i++) {
            int dist = minDistSqPrecomputed(keys.get(i), pxs, pzs, validPlayers);
            scored[i] = (((long) dist) << 32) | (i & 0xFFFFFFFFL);
        }
        java.util.Arrays.sort(scored);
        java.util.ArrayList<Long> tmp = new java.util.ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            tmp.add(keys.get((int) scored[i]));
        }
        keys.clear();
        keys.addAll(tmp);
    }

    private static int minDistSqPrecomputed(long chunkKey, int[] pxs, int[] pzs, int validPlayers) {
        int cx = (int) chunkKey;
        int cz = (int) (chunkKey >> 32);
        int best = Integer.MAX_VALUE;
        for (int i = 0; i < validPlayers; i++) {
            int dx = cx - pxs[i];
            int dz = cz - pzs[i];
            int d = dx * dx + dz * dz;
            if (d < best) best = d;
        }
        return best;
    }

    private static int minPlayerDistSq(WorldServer world, long chunkKey) {
        int cx = (int) chunkKey;
        int cz = (int) (chunkKey >> 32);
        int best = Integer.MAX_VALUE;
        for (int i = 0; i < world.playerEntities.size(); i++) {
            net.minecraft.entity.player.EntityPlayer p = world.playerEntities.get(i);
            if (p == null) continue;
            int px = ((int) Math.floor(p.posX)) >> 4;
            int pz = ((int) Math.floor(p.posZ)) >> 4;
            int dx = cx - px;
            int dz = cz - pz;
            int d = dx * dx + dz * dz;
            if (d < best) best = d;
        }
        return best;
    }

    public void enqueueSelfHeal(WorldServer world, int cx, int cz) {
        if (world == null) {
            return;
        }
        long key = ChunkPos.asLong(cx, cz);
        java.util.Set<Long> set = this.pendingLightSet.computeIfAbsent(world,
                w -> java.util.concurrent.ConcurrentHashMap.newKeySet());
        if (set.add(key)) {
            this.pendingLight.computeIfAbsent(world, w -> new ConcurrentLinkedQueue<>()).add(key);
        }
    }

    public void requestLight(WorldServer world, int cx, int cz) {
        if (!world.isCallingFromMinecraftThread()) {
            return;
        }
        Chunk c = world.getChunkProvider().getLoadedChunk(cx, cz);
        if (c != null) {
            scheduleLight(world, cx, cz, c);
        }
    }

    private void scheduleLight(WorldServer world, int cx, int cz, Chunk chunk) {
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (world.getChunkProvider().getLoadedChunk(cx + dx, cz + dz) == null) {
                    enqueueSelfHeal(world, cx, cz);
                    return;
                }
            }
        }
        runLight(chunk);
    }

    private void runLight(Chunk chunk) {
        long lightStart = System.nanoTime();
        try {
            chunk.checkLight();
        } catch (Throwable t) {
            WorldFlow.LOGGER.debug("[WorldFlow] Light check exception on chunk [{}, {}]", chunk.x, chunk.z, t);
        } finally {
            this.totalLightNanos.addAndGet(System.nanoTime() - lightStart);
            this.totalLightCount.incrementAndGet();
        }
    }

    private void processPendingLights(WorldServer world, int budget, boolean uncapped) {
        Queue<Long> queue = this.pendingLight.get(world);
        if (queue == null || queue.isEmpty()) {
            return;
        }
        java.util.Set<Long> set = this.pendingLightSet.get(world);
        long deadlineNanos = System.nanoTime() + 4_000_000L; // Hard 4 ms/tick budget: never freeze the server thread.
        // Prioritize chunks nearest to players so spawn/obsidian cage heals immediately instead of waiting behind outer chunks.
        if (queue.size() > budget && !world.playerEntities.isEmpty()) {
            java.util.ArrayList<Long> all = new java.util.ArrayList<>(queue.size());
            Long k;
            while ((k = queue.poll()) != null) {
                all.add(k);
            }
            sortChunkKeysByPlayerDist(world, all);
            queue.addAll(all);
        }
        int checks = Math.min(queue.size(), Math.max(32, budget * 2));
        int done = 0;
        while (done < budget && checks-- > 0 && System.nanoTime() < deadlineNanos) {
            Long key = queue.poll();
            if (key == null) {
                break;
            }
            int cx = (int) key.longValue();
            int cz = (int) (key.longValue() >> 32);
            Chunk chunk = world.getChunkProvider().getLoadedChunk(cx, cz);
            java.util.concurrent.ConcurrentHashMap<Long, Integer> worldHealAttempts =
                    this.healAttempts.computeIfAbsent(world, w -> new java.util.concurrent.ConcurrentHashMap<>());
            java.util.Set<Long> worldWarnedStuck =
                    this.warnedHealStuck.computeIfAbsent(world, w -> java.util.concurrent.ConcurrentHashMap.newKeySet());
            if (chunk == null) {
                if (set != null) set.remove(key);
                worldHealAttempts.remove(key);
                continue;
            }
            if (chunk.isTerrainPopulated() && chunk.isLightPopulated()) {
                if (set != null) set.remove(key);
                worldHealAttempts.remove(key);
                worldWarnedStuck.remove(key);
                if (chunk instanceof IWorldFlowChunk) {
                    ((IWorldFlowChunk) chunk).worldflow$setTicked(true);
                }
                PlayerChunkMapEntry entry = world.getPlayerChunkMap().getEntry(cx, cz);
                if (entry != null) {
                    if (entry instanceof IPlayerChunkMapEntry) {
                        ((IPlayerChunkMapEntry) entry).worldflow$setChunk(chunk);
                    }
                    if (!uncapped && this.packetsSentThisTick.get() >= NORMAL_MAX_TOTAL_PACKETS_PER_TICK) {
                        enqueueFullChunkResend(world, cx, cz);
                    } else {
                        entry.sendToPlayers();
                        this.packetsSentThisTick.incrementAndGet();
                    }
                }
                continue;
            }
            boolean ready = true;
            for (int dx = -1; dx <= 1 && ready; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    if (world.getChunkProvider().getLoadedChunk(cx + dx, cz + dz) == null) {
                        ready = false;
                        break;
                    }
                }
            }
            if (ready) {
                done++;
                boolean wasUnpopulated = !chunk.isTerrainPopulated();
                if (wasUnpopulated) {
                    try {
                        chunk.populate(world.getChunkProvider(), world.getChunkProvider().chunkGenerator);
                    } catch (Throwable popErr) {
                        WorldFlow.LOGGER.warn("[WorldFlow] Self-heal populate failed for chunk [{}, {}]", cx, cz, popErr);
                    }
                }
                if (!chunk.isLightPopulated()) {
                    runLight(chunk);
                }
                if (!chunk.isLightPopulated()) {
                    int tries = worldHealAttempts.merge(key, 1, Integer::sum);
                    if (tries >= 2) {
                        if (worldWarnedStuck.add(key)) {
                            WorldFlow.LOGGER.debug("[WF-HEAL-STUCK] dim={} chunk [{}, {}] still lightPop=false after {} checkLight tries (terrainPop={}); stopping retries until neighbor publishes",
                                    world.provider != null ? world.provider.getDimension() : 0, cx, cz, tries, chunk.isTerrainPopulated());
                        }
                        if (set != null) set.remove(key);
                        worldHealAttempts.remove(key);
                    } else {
                        queue.add(key);
                    }
                    continue;
                }
                worldHealAttempts.remove(key);
                worldWarnedStuck.remove(key);
                if (set != null) set.remove(key);
                if (chunk.isTerrainPopulated() && chunk.isLightPopulated()) {
                    if (chunk instanceof IWorldFlowChunk) {
                        ((IWorldFlowChunk) chunk).worldflow$setTicked(true);
                    }
                    PlayerChunkMapEntry entry = world.getPlayerChunkMap().getEntry(cx, cz);
                    if (entry != null) {
                        if (entry instanceof IPlayerChunkMapEntry) {
                            ((IPlayerChunkMapEntry) entry).worldflow$setChunk(chunk);
                        }
                        if (!uncapped && this.packetsSentThisTick.get() >= NORMAL_MAX_TOTAL_PACKETS_PER_TICK) {
                            enqueueFullChunkResend(world, cx, cz);
                        } else {
                            entry.sendToPlayers();
                            this.packetsSentThisTick.incrementAndGet();
                        }
                    }
                    if (wasUnpopulated) {
                        WorldFlow.LOGGER.info("[WorldFlow] Self-healed unpopulated/unlit chunk [{}, {}] and synced to players", cx, cz);
                    }
                }
            } else {
                queue.add(key);
            }
        }
    }

    /**
     * Removes tile entities that cannot legally exist at their position.
     * A TE must never outlive the block that owns it: mods iterate these maps during tick
     * (nuclearcraft radiation, hoppers, capabilities) and throw if the block state changed.
     */
    /** Worker-side TE cleanup on a private ProtoChunk (no World lists touched). */
    public static int sanitizeChunkTileEntities(Chunk chunk) {
        if (chunk == null) return 0;
        int removed = 0;
        try {
            net.minecraft.block.state.IBlockState dummy = null;
            java.util.Iterator<java.util.Map.Entry<net.minecraft.util.math.BlockPos, net.minecraft.tileentity.TileEntity>> it =
                    chunk.getTileEntityMap().entrySet().iterator();
            while (it.hasNext()) {
                java.util.Map.Entry<net.minecraft.util.math.BlockPos, net.minecraft.tileentity.TileEntity> e = it.next();
                if (e.getValue() == null) {
                    it.remove();
                    continue;
                }
                net.minecraft.block.state.IBlockState state = chunk.getBlockState(e.getKey());
                if (!state.getBlock().hasTileEntity(state)) {
                    it.remove();
                    removed++;
                }
            }
        } catch (Throwable ignored) {
        }
        return removed;
    }

    private void sanitizeTileEntities(WorldServer world, Chunk chunk) {
        try {
            java.util.Iterator<java.util.Map.Entry<net.minecraft.util.math.BlockPos, net.minecraft.tileentity.TileEntity>> it =
                    chunk.getTileEntityMap().entrySet().iterator();
            int removed = 0;
            java.util.HashSet<net.minecraft.util.math.BlockPos> badPositions = null;
            while (it.hasNext()) {
                java.util.Map.Entry<net.minecraft.util.math.BlockPos, net.minecraft.tileentity.TileEntity> e = it.next();
                if (e.getValue() == null) {
                    it.remove();
                    continue;
                }
                net.minecraft.block.state.IBlockState state = chunk.getBlockState(e.getKey());
                if (!state.getBlock().hasTileEntity(state)) {
                    it.remove();
                    if (badPositions == null) badPositions = new java.util.HashSet<>();
                    badPositions.add(e.getKey());
                    removed++;
                }
            }
            if (badPositions != null) {
                final java.util.HashSet<net.minecraft.util.math.BlockPos> purge = badPositions;
                world.loadedTileEntityList.removeIf(te -> te != null && purge.contains(te.getPos()));
            }
            if (removed > 0) {
                this.teOrphanRemoved.addAndGet(removed);
                WorldFlow.LOGGER.warn("[WorldFlow] Dropped {} orphaned tile entit{} from chunk [{}, {}] (block no longer supports one)",
                        removed, removed == 1 ? "y" : "ies", chunk.x, chunk.z);
            }
        } catch (Throwable t) {
            WorldFlow.LOGGER.debug("[WorldFlow] TE sanitize failed for chunk [{}, {}]", chunk.x, chunk.z, t);
        }
    }

    /** Called from the world-tick START hook (highest priority) before any mod scans TEs. */
    public void maintainTileEntities(WorldServer world) {
        drainTileEntityPurges();
        tileEntityHygiene(world);
    }

    private int hygieneTickCounter = 0;
    private int unloadSweepTicks = 0;
    private int autoWorkerTicks = 0;

    /**
     * Safety net for tile entities that end up on impossible blocks through paths we do not
     * intercept (mods calling Chunk.addTileEntity directly, staged structure writes, plugins).
     * Runs on the main thread every 5s; mods like nuclearcraft iterate this exact list and crash.
     */
    private void tileEntityHygiene(WorldServer world) {
        // Incremental cursor-based safety net for tile entities that end up on impossible
        // blocks through paths we do not intercept. Bounded to HYGIENE_SLICE_SIZE entries
        // and HYGIENE_BUDGET_NANOS per tick so a large world never stalls a server tick.
        if (GenerationScheduler.getInstance().isQuiescing()) {
            return;
        }
        if ((this.hygieneTickCounter++ % HYGIENE_TICK_INTERVAL) != 0) {
            return;
        }
        java.util.List<net.minecraft.tileentity.TileEntity> list = world.loadedTileEntityList;
        int size = list.size();
        this.lastLoadedTeCount = size;
        if (size == 0) {
            this.teHygieneCursor.remove(world);
            return;
        }
        long hygieneStart = System.nanoTime();
        this.hygieneTicksRun.incrementAndGet();
        long deadline = hygieneStart + HYGIENE_BUDGET_NANOS;
        int idx = this.teHygieneCursor.getOrDefault(world, 0);
        if (idx < 0 || idx >= size) {
            idx = 0;
        }
        int checked = 0;
        int removed = 0;
        boolean wrapped = false;
        try {
            while (checked < HYGIENE_SLICE_SIZE && checked < size && System.nanoTime() < deadline) {
                if (idx >= list.size()) {
                    idx = 0;
                    wrapped = true;
                    break;
                }
                net.minecraft.tileentity.TileEntity te = list.get(idx);
                checked++;
                if (te == null || te.isInvalid()) {
                    list.remove(idx);
                    continue;
                }
                net.minecraft.util.math.BlockPos pos = te.getPos();
                if (world.isBlockLoaded(pos)) {
                    net.minecraft.block.state.IBlockState state = world.getBlockState(pos);
                    if (state != null && !state.getBlock().hasTileEntity(state)) {
                        list.remove(idx);
                        removed++;
                        continue;
                    }
                }
                idx++;
                if (idx >= list.size()) {
                    idx = 0;
                    wrapped = true;
                    break;
                }
            }
            if (wrapped) {
                this.teHygieneScanCount.incrementAndGet();
            }
            this.teHygieneCursor.put(world, idx);
            if (removed > 0) {
                this.teHygieneRemoved.addAndGet(removed);
                WorldFlow.LOGGER.warn("[WorldFlow] TE hygiene: dropped {} tile entities sitting on unsupported blocks", removed);
            }
        } catch (Throwable t) {
            this.teHygieneCursor.put(world, 0);
            WorldFlow.LOGGER.debug("[WorldFlow] TE hygiene pass failed", t);
        } finally {
            long sliceDur = System.nanoTime() - hygieneStart;
            this.teHygieneScanNanos.addAndGet(sliceDur);
            this.hygieneMaxSliceNanos.accumulateAndGet(sliceDur, Math::max);
        }
    }

    private static String formatTopHistogram(java.util.HashMap<String, Integer> hist, int limit) {
        if (hist.isEmpty()) {
            return "-";
        }
        java.util.ArrayList<java.util.Map.Entry<String, Integer>> list = new java.util.ArrayList<>(hist.entrySet());
        list.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
        StringBuilder sb = new StringBuilder();
        int lim = Math.min(limit, list.size());
        for (int i = 0; i < lim; i++) {
            if (i > 0) sb.append(',');
            sb.append(list.get(i).getKey()).append(':').append(list.get(i).getValue());
        }
        return sb.toString();
    }

    /** Drops queued work when the world shuts down (singleplayer world reload). */
    public void clearWorld(WorldServer world) {
        if (world != null) {
            this.pendingLight.remove(world);
            this.pendingLightSet.remove(world);
            this.pendingUnload.remove(world);
            this.pendingLightResend.remove(world);
            this.pendingFullChunkResend.remove(world);
            this.healAttempts.remove(world);
            this.warnedHealStuck.remove(world);
            this.teHygieneCursor.remove(world);
        }
    }

    public void reset() {
        this.pendingPublishByWorld.clear();
        this.tePurgeQueue.clear();
        this.pendingLight.clear();
        this.pendingLightSet.clear();
        this.healAttempts.clear();
        this.warnedHealStuck.clear();
        this.pendingUnload.clear();
        this.pendingLightResend.clear();
        this.pendingFullChunkResend.clear();
        this.teHygieneCursor.clear();
    }

    public int getPendingCount() {
        int total = 0;
        for (Queue<StatusHolder> q : this.pendingPublishByWorld.values()) {
            if (q != null) total += q.size();
        }
        return total;
    }
}
