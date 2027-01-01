package com.cleanroommc.worldflow.cascade.staging;

import com.cleanroommc.worldflow.WorldFlow;
import com.cleanroommc.worldflow.config.ModConfig;
import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.entity.Entity;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;

public class CascadeBlockBuffer {
    public static final CascadeBlockBuffer INSTANCE = new CascadeBlockBuffer();

    public static class StagedTick {
        public final BlockPos pos;
        public final Block block;
        public final int delay;
        public final int priority;

        public StagedTick(BlockPos pos, Block block, int delay, int priority) {
            this.pos = pos;
            this.block = block;
            this.delay = delay;
            this.priority = priority;
        }
    }

    /**
     * Compact primitive-array per-chunk staging buffer. Cuts memory footprint from
     * ~112 B/block (StagedBlock + ConcurrentLinkedQueue.Node) down to ~40 B/block
     * with zero per-block wrapper objects, zero node churn, and O(1) tail coalescing.
     */
    private static final class BlockQueue {
        private long[] packedPos = new long[32];
        private IBlockState[] states = new IBlockState[32];
        private long[] sourceOrders = new long[32];
        private int[] srcChunkX = new int[32];
        private int[] srcChunkZ = new int[32];
        private long[] writeSeqs = new long[32];
        @Nullable
        private java.util.HashMap<Integer, NBTTagCompound> teNbts;
        private int size;

        synchronized boolean addIfBelow(long posLong, IBlockState state, @Nullable NBTTagCompound teNbt,
                int srcX, int srcZ, long writeSeq, long sourceOrder, int max) {
            if (this.size > 0 && this.packedPos[this.size - 1] == posLong
                    && this.sourceOrders[this.size - 1] == sourceOrder
                    && this.srcChunkX[this.size - 1] == srcX
                    && this.srcChunkZ[this.size - 1] == srcZ) {
                int last = this.size - 1;
                this.states[last] = state;
                this.writeSeqs[last] = writeSeq;
                if (teNbt != null) {
                    if (this.teNbts == null) this.teNbts = new java.util.HashMap<>(4);
                    this.teNbts.put(last, teNbt);
                } else if (this.teNbts != null) {
                    this.teNbts.remove(last);
                }
                return false; // coalesced in place — no live count increase
            }
            if (this.size >= max) {
                return false;
            }
            if (this.size == this.packedPos.length) {
                int next = this.size < 1024 ? this.size << 1 : this.size + (this.size >> 1);
                if (next > max) next = max;
                if (next <= this.size) next = this.size + 1;
                this.packedPos = java.util.Arrays.copyOf(this.packedPos, next);
                this.states = java.util.Arrays.copyOf(this.states, next);
                this.sourceOrders = java.util.Arrays.copyOf(this.sourceOrders, next);
                this.srcChunkX = java.util.Arrays.copyOf(this.srcChunkX, next);
                this.srcChunkZ = java.util.Arrays.copyOf(this.srcChunkZ, next);
                this.writeSeqs = java.util.Arrays.copyOf(this.writeSeqs, next);
            }
            int idx = this.size++;
            this.packedPos[idx] = posLong;
            this.states[idx] = state;
            this.sourceOrders[idx] = sourceOrder;
            this.srcChunkX[idx] = srcX;
            this.srcChunkZ[idx] = srcZ;
            this.writeSeqs[idx] = writeSeq;
            if (teNbt != null) {
                if (this.teNbts == null) this.teNbts = new java.util.HashMap<>(4);
                this.teNbts.put(idx, teNbt);
            }
            return true;
        }

        synchronized boolean hasEligible(long limit) {
            for (int i = 0; i < this.size; i++) {
                long ord = this.sourceOrders[i];
                if (ord < limit && !com.cleanroommc.worldflow.pipeline.GenerationScheduler.isFeatureWriterActive(ord)) {
                    return true;
                }
            }
            return false;
        }

        synchronized int drainEligible(long limit, ArrayList<StagedBlock> out) {
            int moved = 0;
            int keep = 0;
            java.util.HashMap<Integer, NBTTagCompound> oldTe = this.teNbts;
            java.util.HashMap<Integer, NBTTagCompound> newTe = null;
            for (int i = 0; i < this.size; i++) {
                long ord = this.sourceOrders[i];
                NBTTagCompound nbt = oldTe != null ? oldTe.get(i) : null;
                if (ord < limit && !com.cleanroommc.worldflow.pipeline.GenerationScheduler.isFeatureWriterActive(ord)) {
                    long pl = this.packedPos[i];
                    // Unpack MC 1.12.2 BlockPos.toLong (26-bit X, 12-bit Y, 26-bit Z) without allocating BlockPos.
                    int px = (int) (pl >> 38);
                    int py = (int) ((pl << 26) >> 52);
                    int pz = (int) ((pl << 38) >> 38);
                    out.add(new StagedBlock(px, py, pz, this.states[i], nbt,
                            this.srcChunkX[i], this.srcChunkZ[i], this.writeSeqs[i], ord));
                    moved++;
                } else {
                    if (keep != i) {
                        this.packedPos[keep] = this.packedPos[i];
                        this.states[keep] = this.states[i];
                        this.sourceOrders[keep] = ord;
                        this.srcChunkX[keep] = this.srcChunkX[i];
                        this.srcChunkZ[keep] = this.srcChunkZ[i];
                        this.writeSeqs[keep] = this.writeSeqs[i];
                    }
                    if (nbt != null) {
                        if (newTe == null) newTe = new java.util.HashMap<>(4);
                        newTe.put(keep, nbt);
                    }
                    keep++;
                }
            }
            for (int i = keep; i < this.size; i++) {
                this.states[i] = null;
            }
            this.teNbts = newTe;
            this.size = keep;
            return moved;
        }

        synchronized int size() {
            return this.size;
        }

        synchronized boolean isEmpty() {
            return this.size == 0;
        }

        @Nullable
        synchronized IBlockState findBest(long posLong) {
            IBlockState bestState = null;
            long bestOrd = Long.MIN_VALUE;
            long bestSeq = Long.MIN_VALUE;
            int bestSrcX = Integer.MIN_VALUE;
            int bestSrcZ = Integer.MIN_VALUE;
            for (int i = 0; i < this.size; i++) {
                if (this.packedPos[i] != posLong) continue;
                long ord = this.sourceOrders[i];
                long seq = this.writeSeqs[i];
                int sx = this.srcChunkX[i];
                int sz = this.srcChunkZ[i];
                if (bestState == null
                        || sx > bestSrcX
                        || (sx == bestSrcX && sz > bestSrcZ)
                        || (sx == bestSrcX && sz == bestSrcZ && seq >= bestSeq)) {
                    bestState = this.states[i];
                    bestOrd = ord;
                    bestSeq = seq;
                    bestSrcX = sx;
                    bestSrcZ = sz;
                }
            }
            return bestState;
        }
    }

    private final AtomicLong liveStagedCount = new AtomicLong(0);

    private final Map<Integer, Map<ChunkPos, BlockQueue>> memoryStaging = new ConcurrentHashMap<>();
    private final Map<Integer, Map<Long, ConcurrentLinkedQueue<StagedTick>>> stagedTicks = new ConcurrentHashMap<>();
    private final Map<Integer, Map<Long, ConcurrentLinkedQueue<Entity>>> stagedEntities = new ConcurrentHashMap<>();
    private final Map<Integer, Map<Long, TileEntity>> stagedTileEntities = new ConcurrentHashMap<>();
    public final AtomicLong totalCascadesPrevented = new AtomicLong(0);
    public final AtomicLong totalBlocksStaged = new AtomicLong(0);
    public final AtomicLong totalBlocksFlushed = new AtomicLong(0);
    public final AtomicLong totalEntitiesStaged = new AtomicLong(0);
    public final AtomicLong totalEntitiesFlushed = new AtomicLong(0);
    private final AtomicLong writeSequence = new AtomicLong(0);
    private final ConcurrentHashMap<String, AtomicLong> sourceCounts = new ConcurrentHashMap<>();
    private final Map<World, CascadeSavedData> savedDataCache =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());
    private volatile long lastSourceLogMs = 0L;
    private int flushCursor = 0;
    private final ThreadLocal<ArrayList<ChunkPos>> flushTargetsScratch = ThreadLocal.withInitial(ArrayList::new);

    private static final int MAX_STAGED_ENTITIES_PER_CHUNK = 512;
    private static final int MAX_STAGED_TICKS_PER_CHUNK = 1024;
    private static final int MAX_STAGED_TES_PER_DIM = 16384;

    public String getTopSourcesSnapshot(int limit) {
        if (this.sourceCounts.isEmpty()) {
            return "none";
        }
        java.util.List<Map.Entry<String, AtomicLong>> list = new ArrayList<>(this.sourceCounts.entrySet());
        list.sort((a, b) -> Long.compare(b.getValue().get(), a.getValue().get()));
        StringBuilder sb = new StringBuilder();
        int lim = Math.min(limit, list.size());
        for (int i = 0; i < lim; i++) {
            if (i > 0) sb.append(" | ");
            sb.append(list.get(i).getKey()).append('=').append(list.get(i).getValue().get());
        }
        return sb.toString();
    }

    public void stageEntity(WorldServer world, Entity entity) {
        if (world == null || entity == null) return;
        int dim = world.provider.getDimension();
        int chunkX = MathHelper.floor(entity.posX / 16.0);
        int chunkZ = MathHelper.floor(entity.posZ / 16.0);
        long key = ChunkPos.asLong(chunkX, chunkZ);
        Map<Long, ConcurrentLinkedQueue<Entity>> dimMap =
                this.stagedEntities.computeIfAbsent(dim, d -> new ConcurrentHashMap<>());
        ConcurrentLinkedQueue<Entity> queue = dimMap.get(key);
        if (queue == null) {
            queue = dimMap.computeIfAbsent(key, c -> new ConcurrentLinkedQueue<>());
        }
        if (queue.size() >= MAX_STAGED_ENTITIES_PER_CHUNK) {
            return;
        }
        queue.add(entity);
        totalEntitiesStaged.incrementAndGet();
    }

    public void stageTickUpdate(WorldServer world, BlockPos pos, Block block, int delay, int priority) {
        if (world == null || pos == null || block == null) return;
        int dim = world.provider.getDimension();
        long key = ChunkPos.asLong(pos.getX() >> 4, pos.getZ() >> 4);
        Map<Long, ConcurrentLinkedQueue<StagedTick>> dimMap =
                this.stagedTicks.computeIfAbsent(dim, d -> new ConcurrentHashMap<>());
        ConcurrentLinkedQueue<StagedTick> queue = dimMap.get(key);
        if (queue == null) {
            queue = dimMap.computeIfAbsent(key, c -> new ConcurrentLinkedQueue<>());
        }
        if (queue.size() >= MAX_STAGED_TICKS_PER_CHUNK) {
            return;
        }
        queue.add(new StagedTick(pos, block, delay, priority));
    }

    public void stageTileEntity(World world, BlockPos pos, @Nullable TileEntity tileEntity) {
        if (world == null || pos == null) return;
        int dim = world.provider.getDimension();
        if (tileEntity == null) {
            Map<Long, TileEntity> existing = this.stagedTileEntities.get(dim);
            if (existing != null && !existing.isEmpty()) {
                existing.remove(pos.toLong());
            }
            return;
        }
        Map<Long, TileEntity> map = this.stagedTileEntities.computeIfAbsent(dim, d -> new ConcurrentHashMap<>());
        long key = pos.toLong();
        if (map.containsKey(key) || map.size() < MAX_STAGED_TES_PER_DIM) {
            map.put(key, tileEntity);
        }
    }

    @Nullable
    public TileEntity getStagedTileEntity(World world, BlockPos pos) {
        if (world == null || pos == null) return null;
        Map<Long, TileEntity> map = this.stagedTileEntities.get(world.provider.getDimension());
        return map != null ? map.get(pos.toLong()) : null;
    }

    private static Chunk loadedChunk(World world, int chunkX, int chunkZ) {
        if (!(world instanceof WorldServer)) return null;
        WorldServer ws = (WorldServer) world;
        if (ws.getMinecraftServer() != null && ws.getMinecraftServer().isCallingFromMinecraftThread()) {
            return ws.getChunkProvider().getLoadedChunk(chunkX, chunkZ);
        }
        return com.cleanroommc.worldflow.pipeline.isolation.PublishedChunkMirror.get(ws, chunkX, chunkZ);
    }

    public void stageBlock(World world, BlockPos pos, IBlockState state, @Nullable NBTTagCompound teNbt, String sourceName) {
        if (world == null || pos == null || state == null) return;
        int dim = world.provider.getDimension();
        int chunkX = pos.getX() >> 4;
        int chunkZ = pos.getZ() >> 4;

        boolean generating = com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView.isGenerating();
        boolean mainThread = world instanceof WorldServer && ((WorldServer) world).getMinecraftServer() != null && ((WorldServer) world).getMinecraftServer().isCallingFromMinecraftThread();
        if (!generating && mainThread && world.getChunkProvider() instanceof net.minecraft.world.gen.ChunkProviderServer) {
            Chunk loaded = loadedChunk(world, chunkX, chunkZ);
            if (loaded != null) {
                java.util.concurrent.locks.ReentrantLock lock = loaded instanceof com.cleanroommc.worldflow.pipeline.IWorldFlowChunk
                        ? ((com.cleanroommc.worldflow.pipeline.IWorldFlowChunk) loaded).worldflow$chunkLock() : null;
                if (lock != null) lock.lock();
                try {
                    IBlockState old = loaded.setBlockState(pos, state);
                    if (old != null) {
                        if (teNbt != null) {
                            TileEntity te = loaded.getTileEntity(pos, Chunk.EnumCreateEntityType.CHECK);
                            if (te == null && state.getBlock().hasTileEntity(state)) {
                                te = state.getBlock().createTileEntity(world, state);
                                if (te != null) {
                                    te.setWorld(world);
                                    te.setPos(pos);
                                    loaded.addTileEntity(pos, te);
                                }
                            }
                            if (te != null) {
                                te.readFromNBT(teNbt);
                                te.markDirty();
                            }
                        }
                        loaded.markDirty();
                        return;
                    }
                } finally {
                    if (lock != null) lock.unlock();
                }
            }
        }

        ChunkPos chunkPos = new ChunkPos(chunkX, chunkZ);
        Map<ChunkPos, BlockQueue> dimMap =
                memoryStaging.computeIfAbsent(dim, d -> new ConcurrentHashMap<>());
        int sourceChunkX = chunkX;
        int sourceChunkZ = chunkZ;
        long sourceOrder = 0L;
        com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView.GenerationWorkerContext genCtx =
                com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView.getContext();
        if (genCtx != null && genCtx.centerPos != null) {
            sourceChunkX = genCtx.centerPos.x;
            sourceChunkZ = genCtx.centerPos.z;
            sourceOrder = genCtx.orderSeq;
        }
        final long posLong = pos.toLong();
        final int fSrcX = sourceChunkX;
        final int fSrcZ = sourceChunkZ;
        final long fSeq = this.writeSequence.getAndIncrement();
        final long fOrder = sourceOrder;
        final boolean[] staged = new boolean[1];
        dimMap.compute(chunkPos, (cp, queue) -> {
            if (queue == null) queue = new BlockQueue();
            if (queue.addIfBelow(posLong, state, teNbt, fSrcX, fSrcZ, fSeq, fOrder, ModConfig.GENERAL.maxStagedBlocksPerChunk)) {
                staged[0] = true;
            }
            return queue;
        });
        if (staged[0]) {
            liveStagedCount.incrementAndGet();
            totalBlocksStaged.incrementAndGet();
            totalCascadesPrevented.incrementAndGet();
            if (sourceName != null) {
                this.sourceCounts.computeIfAbsent(sourceName, k -> new AtomicLong(0)).incrementAndGet();
            }
            if (ModConfig.GENERAL.logPreventedCascades) {
                WorldFlow.LOGGER.info("Prevented chunk cascade from [{}] -> staged block at {} (Chunk [{}, {}] in Dim {})",
                        sourceName, pos, chunkX, chunkZ, dim);
            }
        }
    }

    public boolean hasStagedBlocks(World world, int chunkX, int chunkZ) {
        int dim = world.provider.getDimension();
        Map<ChunkPos, BlockQueue> dimMap = memoryStaging.get(dim);
        if (dimMap == null) return false;
        BlockQueue queue = dimMap.get(new ChunkPos(chunkX, chunkZ));
        return queue != null && !queue.isEmpty();
    }

    /** Applies staged blocks only. Worker calls must target an unpublished ProtoChunk. */
    public int flushChunkBlocksOnly(WorldServer world, Chunk chunk) {
        return flushChunkBlocksOnlyBefore(world, chunk, Long.MAX_VALUE);
    }

    /**
     * Applies staged blocks with sourceOrder < maxSourceOrderExclusive. Entries from
     * younger-order sources stay staged for later commit (deterministic request order).
     */
    public int flushChunkBlocksOnlyBefore(WorldServer world, Chunk chunk, long maxSourceOrderExclusive) {
        return flushChunkBlocksOnlyBefore(world, chunk, maxSourceOrderExclusive, Long.MAX_VALUE);
    }

    /**
     * Applies staged blocks with sourceOrder < maxSourceOrderExclusive, stopping cleanly
     * and requeuing remaining entries if {@code deadlineNanos} is reached.
     */
    public int flushChunkBlocksOnlyBefore(WorldServer world, Chunk chunk, long maxSourceOrderExclusive, long deadlineNanos) {
        if (world == null || chunk == null) return 0;
        boolean mainThread = world.getMinecraftServer() != null && world.getMinecraftServer().isCallingFromMinecraftThread();
        if (!mainThread && chunk.isLoaded()) {
            // Live chunks are server-owned; leave the queue for the tick-thread flush.
            return 0;
        }
        int dim = world.provider.getDimension();
        ChunkPos chunkPos = chunk.getPos();
        Map<ChunkPos, BlockQueue> dimMap = memoryStaging.get(dim);
        final ArrayList<StagedBlock> blocksToPlace = new ArrayList<>();
        if (dimMap != null) {
            final long limit = maxSourceOrderExclusive;
            BlockQueue peekQueue = dimMap.get(chunkPos);
            if (peekQueue != null && peekQueue.hasEligible(limit)) {
                dimMap.computeIfPresent(chunkPos, (cp, existing) -> {
                    int moved = existing.drainEligible(limit, blocksToPlace);
                    if (moved > 0) {
                        liveStagedCount.addAndGet(-moved);
                    }
                    return existing.isEmpty() ? null : existing;
                });
            }
        }

        if (ModConfig.GENERAL.persistStagedBlocks) {
            CascadeSavedData savedData = getCachedSavedData(world);
            if (!savedData.getStagedBlocks().isEmpty()) {
                java.util.List<StagedBlock> savedList = savedData.getStagedBlocks().get(chunkPos);
                if (savedList != null && !savedList.isEmpty()) {
                    boolean changed = false;
                    java.util.Iterator<StagedBlock> it = savedList.iterator();
                    while (it.hasNext()) {
                        StagedBlock b = it.next();
                        if (b.sourceOrder < maxSourceOrderExclusive) {
                            blocksToPlace.add(b);
                            it.remove();
                            changed = true;
                        }
                    }
                    if (changed) {
                        if (savedList.isEmpty()) {
                            savedData.getStagedBlocks().remove(chunkPos);
                        }
                        savedData.markDirty();
                    }
                }
            }
        }

        if (blocksToPlace.isEmpty()) {
            return 0;
        }
        // Canonical spatial order (approach-direction invariant): source chunk (cx, cz), then per-source seq.
        // Note: sourceOrder (arrival seq) is kept solely for active-writer flush eligibility above.
        blocksToPlace.sort((a, b) -> {
            int c = Integer.compare(a.sourceChunkX, b.sourceChunkX);
            if (c != 0) return c;
            c = Integer.compare(a.sourceChunkZ, b.sourceChunkZ);
            if (c != 0) return c;
            return Long.compare(a.writeSeq, b.writeSeq);
        });

        if (com.cleanroommc.worldflow.pipeline.WorldFlowAssertions.enabled()) {
            for (int i = 1; i < blocksToPlace.size(); i++) {
                StagedBlock prev = blocksToPlace.get(i - 1);
                StagedBlock cur = blocksToPlace.get(i);
                boolean ordered = prev.sourceChunkX < cur.sourceChunkX
                        || (prev.sourceChunkX == cur.sourceChunkX && (prev.sourceChunkZ < cur.sourceChunkZ
                        || (prev.sourceChunkZ == cur.sourceChunkZ && prev.writeSeq <= cur.writeSeq)));
                com.cleanroommc.worldflow.pipeline.WorldFlowAssertions.check(ordered,
                        "M4 canonical write-log order violation at index " + i);
            }
        }
        int count = 0;
        boolean oldCapture = false;
        if (mainThread) {
            oldCapture = world.captureBlockSnapshots;
            world.captureBlockSnapshots = false;
        }
        java.util.concurrent.locks.ReentrantLock chunkLock = chunk instanceof com.cleanroommc.worldflow.pipeline.IWorldFlowChunk
                ? ((com.cleanroommc.worldflow.pipeline.IWorldFlowChunk) chunk).worldflow$chunkLock() : null;
        if (chunkLock != null) chunkLock.lock();
        boolean[] touchedColumns = new boolean[256];

        int processed = 0;
        boolean bulkFlush = blocksToPlace.size() > 64;
        boolean live = chunk.isLoaded();
        java.util.HashSet<BlockPos> removedTePositions = null;
        java.util.Set<TileEntity> pendingAddTes = null;
        java.util.HashMap<Long, Integer> lastIndexByPos = null;
        try {
            net.minecraft.world.chunk.storage.ExtendedBlockStorage[] sections = chunk.getBlockStorageArray();
            BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();
            if (blocksToPlace.size() > 1) {
                lastIndexByPos = new java.util.HashMap<>(blocksToPlace.size() * 2);
                for (int bi = 0; bi < blocksToPlace.size(); bi++) {
                    StagedBlock sb = blocksToPlace.get(bi);
                    mpos.setPos(sb.x, sb.y, sb.z);
                    lastIndexByPos.put(mpos.toLong(), bi);
                }
            }
            for (int bi = 0; bi < blocksToPlace.size(); bi++) {
                if (deadlineNanos != Long.MAX_VALUE && (bi & 63) == 63 && System.nanoTime() >= deadlineNanos) {
                    break;
                }
                StagedBlock staged = blocksToPlace.get(bi);
                int y = staged.y;
                if (y < 0 || y >= 256) {
                    processed = bi + 1;
                    continue;
                }
                mpos.setPos(staged.x, y, staged.z);
                int sectionIndex = y >> 4;
                IBlockState state = staged.state;
                net.minecraft.world.chunk.storage.ExtendedBlockStorage section = sections[sectionIndex];
                if (section == null) {
                    if (state.getBlock() == net.minecraft.init.Blocks.AIR) {
                        processed = bi + 1;
                        continue;
                    }
                    section = new net.minecraft.world.chunk.storage.ExtendedBlockStorage(sectionIndex << 4, !world.provider.isNether());
                    sections[sectionIndex] = section;
                }
                int lx = staged.x & 15;
                int lz = staged.z & 15;
                IBlockState oldState = section.get(lx, y & 15, lz);
                section.set(lx, y & 15, lz, state);
                count++;
                totalBlocksFlushed.incrementAndGet();
                touchedColumns[(lz << 4) | lx] = true;

                long posLong = mpos.toLong();
                boolean isLastForPos = lastIndexByPos == null || Integer.valueOf(bi).equals(lastIndexByPos.get(posLong));
                TileEntity liveTe = null;
                if (isLastForPos) {
                    Map<Long, TileEntity> teMap = this.stagedTileEntities.get(dim);
                    if (teMap != null && !teMap.isEmpty()) {
                        liveTe = teMap.remove(posLong);
                    }
                }
                boolean stateHasTe = state.getBlock().hasTileEntity(state);
                if (!stateHasTe) {
                    boolean hadTe = (oldState != null && oldState.getBlock().hasTileEntity(oldState))
                            || (!chunk.getTileEntityMap().isEmpty() && chunk.getTileEntityMap().containsKey(mpos));
                    if (hadTe) {
                        BlockPos pos = mpos.toImmutable();
                        chunk.removeTileEntity(pos);
                        if (live && mainThread) {
                            if (removedTePositions == null) removedTePositions = new java.util.HashSet<>();
                            removedTePositions.add(pos);
                        }
                    }
                    if (liveTe != null) {
                        liveTe.invalidate();
                    }
                } else if (!isLastForPos) {
                    // Defer TE attachment/invalidation until the final staged entry for this position.
                    if (oldState != null && oldState.getBlock() != state.getBlock() && !chunk.getTileEntityMap().isEmpty()
                            && chunk.getTileEntityMap().containsKey(mpos)) {
                        BlockPos pos = mpos.toImmutable();
                        chunk.removeTileEntity(pos);
                        if (live && mainThread) {
                            if (removedTePositions == null) removedTePositions = new java.util.HashSet<>();
                            removedTePositions.add(pos);
                        }
                    }
                } else if (liveTe != null && !liveTe.isInvalid()) {
                    // Prefer the live staged TE: generators place blocks via setBlockState and then
                    // mutate the returned TE (setLootTable, setInventorySlotContents, setEntityId).
                    // Replacing it with an earlier NBT snapshot wipes loot chests and resets spawners.
                    BlockPos pos = mpos.toImmutable();
                    TileEntity existing = chunk.getTileEntity(pos, Chunk.EnumCreateEntityType.CHECK);
                    if (existing != null && existing != liveTe && oldState != null && oldState.getBlock() != state.getBlock()) {
                        chunk.removeTileEntity(pos);
                        if (live && mainThread) {
                            if (removedTePositions == null) removedTePositions = new java.util.HashSet<>();
                            removedTePositions.add(pos);
                        }
                    }
                    liveTe.setWorld(world);
                    liveTe.setPos(pos);
                    chunk.addTileEntity(pos, liveTe);
                    liveTe.markDirty();
                    if (live && mainThread) {
                        if (pendingAddTes == null) {
                            pendingAddTes = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
                        }
                        pendingAddTes.add(liveTe);
                    }
                } else if (staged.tileEntityNbt != null) {
                    BlockPos pos = mpos.toImmutable();
                    TileEntity te = chunk.getTileEntity(pos, Chunk.EnumCreateEntityType.CHECK);
                    if (te != null && oldState != null && oldState.getBlock() != state.getBlock()) {
                        chunk.removeTileEntity(pos);
                        if (live && mainThread) {
                            if (removedTePositions == null) removedTePositions = new java.util.HashSet<>();
                            removedTePositions.add(pos);
                        }
                        te = null;
                    }
                    if (te == null) {
                        te = state.getBlock().createTileEntity(world, state);
                        if (te != null) {
                            te.setWorld(world);
                            te.setPos(pos);
                            chunk.addTileEntity(pos, te);
                        }
                    }
                    if (te != null) {
                        te.readFromNBT(staged.tileEntityNbt);
                        te.markDirty();
                    }
                    if (te != null && live && mainThread) {
                        if (pendingAddTes == null) {
                            pendingAddTes = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
                        }
                        pendingAddTes.add(te);
                    }
                } else {
                    BlockPos pos = mpos.toImmutable();
                    TileEntity te = chunk.getTileEntity(pos, Chunk.EnumCreateEntityType.CHECK);
                    if (te != null && oldState != null && oldState.getBlock() != state.getBlock()) {
                        chunk.removeTileEntity(pos);
                        if (live && mainThread) {
                            if (removedTePositions == null) removedTePositions = new java.util.HashSet<>();
                            removedTePositions.add(pos);
                        }
                        te = null;
                    }
                    if (te == null) {
                        te = state.getBlock().createTileEntity(world, state);
                        if (te != null) {
                            te.setWorld(world);
                            te.setPos(pos);
                            chunk.addTileEntity(pos, te);
                        }
                    }
                    if (te != null && live && mainThread) {
                        if (pendingAddTes == null) {
                            pendingAddTes = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
                        }
                        pendingAddTes.add(te);
                    }
                }
                if (live && mainThread && !bulkFlush) {
                    try {
                        world.notifyBlockUpdate(mpos.toImmutable(), oldState, state, 3);
                    } catch (Throwable ignored) {
                    }
                }
                processed = bi + 1;
            }
            if (count > 0) {
                if (chunk instanceof com.cleanroommc.worldflow.pipeline.IWorldFlowChunk) {
                    com.cleanroommc.worldflow.pipeline.IWorldFlowChunk wfChunk =
                            (com.cleanroommc.worldflow.pipeline.IWorldFlowChunk) chunk;
                    for (int idx = 0; idx < touchedColumns.length; idx++) {
                        if (touchedColumns[idx]) {
                            wfChunk.worldflow$updateHeightMapColumn(idx & 15, idx >> 4);
                        }
                    }
                }
                chunk.markDirty();
                if (live && mainThread) {
                    try {
                        world.markBlockRangeForRenderUpdate(chunkPos.getXStart(), 0, chunkPos.getZStart(),
                                chunkPos.getXEnd(), 255, chunkPos.getZEnd());
                        if (bulkFlush) {
                            net.minecraft.server.management.PlayerChunkMapEntry entry =
                                    world.getPlayerChunkMap().getEntry(chunkPos.x, chunkPos.z);
                            if (entry != null && entry.isSentToPlayers()) {
                                com.cleanroommc.worldflow.pipeline.PublishManager pm =
                                        com.cleanroommc.worldflow.pipeline.PublishManager.INSTANCE;
                                if (deadlineNanos == Long.MAX_VALUE
                                        || pm.packetsSentThisTick.get() < com.cleanroommc.worldflow.pipeline.PublishManager.NORMAL_MAX_TOTAL_PACKETS_PER_TICK) {
                                    com.cleanroommc.worldflow.pipeline.lighting.AlfheimThreadLocalLight.setSkipPacketLightFlush(true);
                                    try {
                                        entry.sendPacket(new net.minecraft.network.play.server.SPacketChunkData(chunk, 65535));
                                        pm.packetsSentThisTick.incrementAndGet();
                                    } finally {
                                        com.cleanroommc.worldflow.pipeline.lighting.AlfheimThreadLocalLight.setSkipPacketLightFlush(false);
                                    }
                                } else {
                                    pm.enqueueFullChunkResend(world, chunkPos.x, chunkPos.z);
                                }
                            }
                        }
                        com.cleanroommc.worldflow.pipeline.PublishManager.INSTANCE.requestLight(world, chunkPos.x, chunkPos.z);
                    } catch (Throwable ignored) {
                    }
                }
            }
            if (processed < blocksToPlace.size()) {
                Map<ChunkPos, BlockQueue> requeueMap =
                        memoryStaging.computeIfAbsent(dim, d -> new ConcurrentHashMap<>());
                BlockQueue requeueQueue =
                        requeueMap.computeIfAbsent(chunkPos, cp -> new BlockQueue());
                for (int i = processed; i < blocksToPlace.size(); i++) {
                    StagedBlock sb = blocksToPlace.get(i);
                    if (requeueQueue.addIfBelow(new BlockPos(sb.x, sb.y, sb.z).toLong(), sb.state, sb.tileEntityNbt,
                            sb.sourceChunkX, sb.sourceChunkZ, sb.writeSeq, sb.sourceOrder,
                            ModConfig.GENERAL.maxStagedBlocksPerChunk)) {
                        liveStagedCount.incrementAndGet();
                    }
                }
            }
        } catch (Throwable t) {
            if (processed < blocksToPlace.size()) {
                Map<ChunkPos, BlockQueue> requeueMap =
                        memoryStaging.computeIfAbsent(dim, d -> new ConcurrentHashMap<>());
                BlockQueue requeueQueue =
                        requeueMap.computeIfAbsent(chunkPos, cp -> new BlockQueue());
                for (int i = processed; i < blocksToPlace.size(); i++) {
                    StagedBlock sb = blocksToPlace.get(i);
                    if (requeueQueue.addIfBelow(new BlockPos(sb.x, sb.y, sb.z).toLong(), sb.state, sb.tileEntityNbt,
                            sb.sourceChunkX, sb.sourceChunkZ, sb.writeSeq, sb.sourceOrder,
                            ModConfig.GENERAL.maxStagedBlocksPerChunk)) {
                        liveStagedCount.incrementAndGet();
                    }
                }
            }
            WorldFlow.LOGGER.warn("[WorldFlow] Staged block flush failed for chunk [{}, {}]; remaining blocks requeued",
                    chunkPos.x, chunkPos.z, t);
        } finally {
            if (live && mainThread) {
                if (removedTePositions != null) {
                    final java.util.HashSet<BlockPos> rm = removedTePositions;
                    world.loadedTileEntityList.removeIf(te -> te != null && rm.contains(te.getPos()));
                }
                if (pendingAddTes != null && !pendingAddTes.isEmpty()) {
                    java.util.Set<TileEntity> existingTes =
                            java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>(world.loadedTileEntityList.size() + 16));
                    for (int ti = 0; ti < world.loadedTileEntityList.size(); ti++) {
                        TileEntity existingTe = world.loadedTileEntityList.get(ti);
                        if (existingTe != null) {
                            existingTes.add(existingTe);
                        }
                    }
                    Map<BlockPos, TileEntity> chunkTeMap = chunk.getTileEntityMap();
                    for (TileEntity te : pendingAddTes) {
                        if (te != null && !te.isInvalid() && !existingTes.contains(te)
                                && chunkTeMap.get(te.getPos()) == te) {
                            world.addTileEntity(te);
                            existingTes.add(te);
                        }
                    }
                }
            }
            if (chunkLock != null) chunkLock.unlock();
            if (mainThread) {
                world.captureBlockSnapshots = oldCapture;
            }
        }
        return count;
    }

    public void flushBeforeUnload(WorldServer world, Chunk chunk) {
        if (world == null || chunk == null) return;
        flushChunkBlocksOnly(world, chunk);
        if (world.getMinecraftServer() == null || !world.getMinecraftServer().isCallingFromMinecraftThread()) {
            return;
        }
        com.cleanroommc.worldflow.debug.WorldFlowTrace.log("FLUSH_UNLOAD", "dim", world.provider.getDimension(),
                "x", chunk.x, "z", chunk.z);
        // Apply and clear staged ticks/entities while the chunk is still loaded.
        long chunkKey = ChunkPos.asLong(chunk.x, chunk.z);
        int dim = world.provider.getDimension();
        Map<Long, ConcurrentLinkedQueue<StagedTick>> tickDimMap = this.stagedTicks.get(dim);
        if (tickDimMap != null) {
            ConcurrentLinkedQueue<StagedTick> ticks = tickDimMap.remove(chunkKey);
            if (ticks != null) {
                StagedTick t;
                while ((t = ticks.poll()) != null) {
                    try { world.scheduleBlockUpdate(t.pos, t.block, t.delay, t.priority); } catch (Throwable ignored) {}
                }
            }
        }
        Map<Long, ConcurrentLinkedQueue<Entity>> entityDimMap = this.stagedEntities.get(dim);
        if (entityDimMap != null) {
            ConcurrentLinkedQueue<Entity> entities = entityDimMap.remove(chunkKey);
            if (entities != null) {
                Entity e;
                while ((e = entities.poll()) != null) {
                    try { world.spawnEntity(e); totalEntitiesFlushed.incrementAndGet(); } catch (Throwable ignored) {}
                }
            }
        }
    }

    public int flushChunk(WorldServer world, Chunk chunk) {
        if (world == null || chunk == null) return 0;
        int count = flushChunkBlocksOnly(world, chunk);
        if (world.getMinecraftServer() == null || !world.getMinecraftServer().isCallingFromMinecraftThread()) {
            // Ticks/entities are server-only; the publish/tick flush drains them later.
            return count;
        }
        int dim = world.provider.getDimension();
        long chunkKey = ChunkPos.asLong(chunk.x, chunk.z);
        Map<Long, ConcurrentLinkedQueue<StagedTick>> tickDimMap = this.stagedTicks.get(dim);
        if (tickDimMap != null) {
            ConcurrentLinkedQueue<StagedTick> ticks = tickDimMap.remove(chunkKey);
            if (ticks != null) {
                StagedTick t;
                while ((t = ticks.poll()) != null) {
                    try {
                        world.scheduleBlockUpdate(t.pos, t.block, t.delay, t.priority);
                    } catch (Throwable ex) {
                        WorldFlow.LOGGER.debug("[WorldFlow] Error applying staged tick in chunk [{}, {}]", chunk.x, chunk.z, ex);
                    }
                }
            }
        }

        Map<Long, ConcurrentLinkedQueue<Entity>> entityDimMap = this.stagedEntities.get(dim);
        if (entityDimMap != null) {
            ConcurrentLinkedQueue<Entity> entities = entityDimMap.remove(chunkKey);
            if (entities != null) {
                Entity entity;
                while ((entity = entities.poll()) != null) {
                    try {
                        world.spawnEntity(entity);
                        totalEntitiesFlushed.incrementAndGet();
                    } catch (Throwable t) {
                        WorldFlow.LOGGER.debug("[WorldFlow] Error spawning staged entity in chunk [{}, {}]", chunk.x, chunk.z, t);
                    }
                }
            }
        }

        chunk.markDirty();
        return count;
    }

    public void flushStagedEntitiesForLoadedChunks(WorldServer world) {
        if (world == null || world.getMinecraftServer() == null || !world.getMinecraftServer().isCallingFromMinecraftThread()) return;
        int dim = world.provider.getDimension();
        Map<Long, ConcurrentLinkedQueue<Entity>> entityDimMap = this.stagedEntities.get(dim);
        if (entityDimMap == null || entityDimMap.isEmpty()) return;

        com.cleanroommc.worldflow.pipeline.isolation.WorldFlowEntityList entityList =
                world.loadedEntityList instanceof com.cleanroommc.worldflow.pipeline.isolation.WorldFlowEntityList
                        ? (com.cleanroommc.worldflow.pipeline.isolation.WorldFlowEntityList) world.loadedEntityList
                        : null;
        if (entityList != null) {
            entityList.beginBatch();
        }
        try {
            java.util.Iterator<Map.Entry<Long, ConcurrentLinkedQueue<Entity>>> it = entityDimMap.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<Long, ConcurrentLinkedQueue<Entity>> entry = it.next();
                long key = entry.getKey();
                int cx = (int) key;
                int cz = (int) (key >> 32);
                if (world.getChunkProvider().getLoadedChunk(cx, cz) != null) {
                    it.remove();
                    ConcurrentLinkedQueue<Entity> q = entry.getValue();
                    if (q.isEmpty()) continue;
                    ArrayList<Entity> sortedEntities = new ArrayList<>(q.size());
                    Entity entity;
                    while ((entity = q.poll()) != null) {
                        sortedEntities.add(entity);
                    }
                    if (sortedEntities.size() > 1) {
                        // Canonical deterministic entity spawn order (independent of worker arrival timing).
                        sortedEntities.sort((a, b) -> {
                            int c = Double.compare(a.posX, b.posX);
                            if (c != 0) return c;
                            c = Double.compare(a.posY, b.posY);
                            if (c != 0) return c;
                            c = Double.compare(a.posZ, b.posZ);
                            if (c != 0) return c;
                            return a.getClass().getName().compareTo(b.getClass().getName());
                        });
                    }
                    for (int i = 0; i < sortedEntities.size(); i++) {
                        Entity e = sortedEntities.get(i);
                        try {
                            world.spawnEntity(e);
                            totalEntitiesFlushed.incrementAndGet();
                        } catch (Throwable t) {
                            WorldFlow.LOGGER.debug("[WorldFlow] Error spawning staged entity in loaded chunk [{}, {}]", cx, cz, t);
                        }
                    }
                }
            }
        } finally {
            if (entityList != null) {
                entityList.endBatch();
            }
        }
    }

    public void flushStagedTicksForLoadedChunks(WorldServer world) {
        if (world == null || world.getMinecraftServer() == null || !world.getMinecraftServer().isCallingFromMinecraftThread()) return;
        int dim = world.provider.getDimension();
        Map<Long, ConcurrentLinkedQueue<StagedTick>> tickDimMap = this.stagedTicks.get(dim);
        if (tickDimMap == null || tickDimMap.isEmpty()) return;

        java.util.Iterator<Map.Entry<Long, ConcurrentLinkedQueue<StagedTick>>> it = tickDimMap.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Long, ConcurrentLinkedQueue<StagedTick>> entry = it.next();
            long key = entry.getKey();
            int cx = (int) key;
            int cz = (int) (key >> 32);
            if (world.getChunkProvider().getLoadedChunk(cx, cz) != null) {
                it.remove();
                ConcurrentLinkedQueue<StagedTick> q = entry.getValue();
                if (q.isEmpty()) continue;
                ArrayList<StagedTick> sorted = new ArrayList<>(q.size());
                StagedTick t;
                while ((t = q.poll()) != null) {
                    sorted.add(t);
                }
                if (sorted.size() > 1) {
                    // Canonical deterministic tick scheduling order (independent of worker arrival timing).
                    sorted.sort((a, b) -> {
                        int c = Integer.compare(a.delay, b.delay);
                        if (c != 0) return c;
                        c = Integer.compare(a.priority, b.priority);
                        if (c != 0) return c;
                        c = Integer.compare(a.pos.getX(), b.pos.getX());
                        if (c != 0) return c;
                        c = Integer.compare(a.pos.getY(), b.pos.getY());
                        if (c != 0) return c;
                        c = Integer.compare(a.pos.getZ(), b.pos.getZ());
                        if (c != 0) return c;
                        return Integer.compare(Block.getIdFromBlock(a.block), Block.getIdFromBlock(b.block));
                    });
                }
                for (int i = 0; i < sorted.size(); i++) {
                    StagedTick tick = sorted.get(i);
                    try {
                        world.scheduleBlockUpdate(tick.pos, tick.block, tick.delay, tick.priority);
                    } catch (Throwable ex) {
                        WorldFlow.LOGGER.debug("[WorldFlow] Error applying staged tick in loaded chunk [{}, {}]", cx, cz, ex);
                    }
                }
            }
        }
    }

    private CascadeSavedData getCachedSavedData(World world) {
        CascadeSavedData data = this.savedDataCache.get(world);
        if (data == null) {
            data = CascadeSavedData.get(world);
            this.savedDataCache.put(world, data);
        }
        return data;
    }

    public int flushAll(WorldServer world) {
        return flushAll(world, Long.MAX_VALUE);
    }

    /**
     * Flushes staged blocks for loaded chunks with an optional per-tick wall-clock budget.
     * Pass {@link Long#MAX_VALUE} during quiesce/save drains.
     */
    public int flushAll(WorldServer world, long maxBudgetNanos) {
        if (world == null) return 0;
        if (world.getMinecraftServer() == null || !world.getMinecraftServer().isCallingFromMinecraftThread()) {
            return 0;
        }
        long wfFlushStart = System.nanoTime();
        long deadline = maxBudgetNanos >= Long.MAX_VALUE / 2 ? Long.MAX_VALUE : wfFlushStart + maxBudgetNanos;
        int dim = world.provider.getDimension();
        Map<ChunkPos, BlockQueue> dimMap = memoryStaging.get(dim);
        int totalFlushed = 0;
        long barrier = com.cleanroommc.worldflow.pipeline.GenerationScheduler.getInstance().minActiveFeatureOrder();
        if (dimMap != null && !dimMap.isEmpty()) {
            ArrayList<ChunkPos> targets = this.flushTargetsScratch.get();
            targets.clear();
            try {
                for (ChunkPos cp : dimMap.keySet()) {
                    if (world.getChunkProvider().getLoadedChunk(cp.x, cp.z) != null) {
                        targets.add(cp);
                    }
                }
                int n = targets.size();
                if (n > 0) {
                    if (n <= 128) {
                        targets.sort((a, b) -> {
                            int c = Integer.compare(a.x, b.x);
                            return c != 0 ? c : Integer.compare(a.z, b.z);
                        });
                    }
                    int start = (this.flushCursor % n + n) % n;
                    int visited = 0;
                    for (; visited < n; visited++) {
                        if (visited > 0 && System.nanoTime() >= deadline) {
                            break;
                        }
                        ChunkPos cp = targets.get((start + visited) % n);
                        Chunk loaded = world.getChunkProvider().getLoadedChunk(cp.x, cp.z);
                        if (loaded != null) {
                            totalFlushed += flushChunkBlocksOnlyBefore(world, loaded, barrier, deadline);
                        }
                    }
                    this.flushCursor = (start + visited) % n;
                }
            } finally {
                targets.clear();
            }
        }
        if (!com.cleanroommc.worldflow.pipeline.GenerationScheduler.getInstance().hasActiveFeatureWriters()) {
            flushStagedTicksForLoadedChunks(world);
            flushStagedEntitiesForLoadedChunks(world);
        }
        if (totalFlushed > 0) {
            long durNs = System.nanoTime() - wfFlushStart;
            com.cleanroommc.worldflow.debug.WorldFlowTrace.log("FLUSH_ALL", "dim", dim, "flushed", totalFlushed,
                    "remaining", stagedBlockCount(), "threshold", barrier,
                    "durationNs", durNs);
            long nowMs = System.currentTimeMillis();
            if (nowMs - this.lastSourceLogMs >= 10_000L && !this.sourceCounts.isEmpty()) {
                this.lastSourceLogMs = nowMs;
                StringBuilder sb = new StringBuilder();
                this.sourceCounts.entrySet().stream()
                        .sorted((a, b) -> Long.compare(b.getValue().get(), a.getValue().get()))
                        .limit(8)
                        .forEach(e -> {
                            if (sb.length() > 0) sb.append(", ");
                            sb.append(e.getKey()).append('=').append(e.getValue().get());
                        });
                WorldFlow.LOGGER.info("[WorldFlow Staging] totalStaged={} totalFlushed={} remaining={} topSources=[{}]",
                        totalBlocksStaged.get(), totalBlocksFlushed.get(), stagedBlockCount(), sb);
            }
        }
        return totalFlushed;
    }

    public long stagedBlockCount() {
        long count = this.liveStagedCount.get();
        return count < 0L ? 0L : count;
    }

    public int trim(int maxBlocks) {
        long count = stagedBlockCount();
        if (count <= maxBlocks) {
            return 0;
        }
        int removedChunks = 0;
        outer:
        for (Map<ChunkPos, BlockQueue> dimMap : this.memoryStaging.values()) {
            java.util.Iterator<Map.Entry<ChunkPos, BlockQueue>> iterator = dimMap.entrySet().iterator();
            while (iterator.hasNext()) {
                BlockQueue queue = iterator.next().getValue();
                int qSize = queue.size();
                iterator.remove();
                this.liveStagedCount.addAndGet(-qSize);
                count -= qSize;
                removedChunks++;
                if (count <= maxBlocks) {
                    break outer;
                }
            }
        }
        if (removedChunks > 0) {
            WorldFlow.LOGGER.warn("[WorldFlow] Staging cap: trimmed {} chunk entries; {} blocks remain (cap {})",
                    removedChunks, count, maxBlocks);
        }
        return removedChunks;
    }

    public long stagedChunkCount() {
        long count = 0L;
        for (Map<ChunkPos, BlockQueue> map : this.memoryStaging.values()) {
            count += map.size();
        }
        return count;
    }

    public long stagedEntityCount() {
        long count = 0L;
        for (Map<Long, ConcurrentLinkedQueue<Entity>> map : this.stagedEntities.values()) {
            for (ConcurrentLinkedQueue<Entity> q : map.values()) count += q.size();
        }
        return count;
    }

    public long stagedTickCount() {
        long count = 0L;
        for (Map<Long, ConcurrentLinkedQueue<StagedTick>> map : this.stagedTicks.values()) {
            for (ConcurrentLinkedQueue<StagedTick> q : map.values()) count += q.size();
        }
        return count;
    }

    public long stagedTileEntityCount() {
        long count = 0L;
        for (Map<Long, TileEntity> map : this.stagedTileEntities.values()) {
            count += map.size();
        }
        return count;
    }

    @Nullable
    public IBlockState getStagedBlockState(World world, BlockPos pos) {
        if (world == null || pos == null) return null;
        Map<ChunkPos, BlockQueue> dimMap = this.memoryStaging.get(world.provider.getDimension());
        if (dimMap == null) return null;
        BlockQueue queue = dimMap.get(new ChunkPos(pos.getX() >> 4, pos.getZ() >> 4));
        if (queue == null) return null;
        return queue.findBest(pos.toLong());
    }

    public void discardArea(WorldServer world, int centerX, int centerZ, int radius) {
        if (world == null) return;
        int dim = world.provider.getDimension();
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                long key = ChunkPos.asLong(centerX + dx, centerZ + dz);
                ChunkPos cp = new ChunkPos(centerX + dx, centerZ + dz);
                Map<ChunkPos, BlockQueue> blocks = this.memoryStaging.get(dim);
                if (blocks != null) {
                    BlockQueue removed = blocks.remove(cp);
                    if (removed != null) {
                        this.liveStagedCount.addAndGet(-removed.size());
                    }
                }
                Map<Long, ConcurrentLinkedQueue<StagedTick>> ticks = this.stagedTicks.get(dim);
                if (ticks != null) ticks.remove(key);
                Map<Long, ConcurrentLinkedQueue<Entity>> entities = this.stagedEntities.get(dim);
                if (entities != null) entities.remove(key);
            }
        }
        CascadeSavedData savedData = CascadeSavedData.get(world);
        boolean dirty = false;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                if (savedData.getStagedBlocks().remove(new ChunkPos(centerX + dx, centerZ + dz)) != null) {
                    dirty = true;
                }
            }
        }
        if (dirty) savedData.markDirty();
        Map<Long, TileEntity> tes = this.stagedTileEntities.get(dim);
        if (tes != null) {
            int minX = (centerX - radius) << 4;
            int maxX = ((centerX + radius) << 4) + 15;
            int minZ = (centerZ - radius) << 4;
            int maxZ = ((centerZ + radius) << 4) + 15;
            tes.keySet().removeIf(key -> {
                BlockPos p = BlockPos.fromLong(key);
                return p.getX() >= minX && p.getX() <= maxX && p.getZ() >= minZ && p.getZ() <= maxZ;
            });
        }
    }

    public void clearDimension(int dim) {
        Map<ChunkPos, BlockQueue> removed = this.memoryStaging.remove(dim);
        if (removed != null) {
            for (BlockQueue q : removed.values()) {
                this.liveStagedCount.addAndGet(-q.size());
            }
        }
        this.stagedTicks.remove(dim);
        this.stagedEntities.remove(dim);
        this.stagedTileEntities.remove(dim);
    }

    public void clear() {
        this.memoryStaging.clear();
        this.liveStagedCount.set(0);
        this.stagedTicks.clear();
        this.stagedEntities.clear();
        this.stagedTileEntities.clear();
        this.sourceCounts.clear();
        this.savedDataCache.clear();
        this.flushCursor = 0;
    }

    public int getCurrentlyStagedCount() {
        long c = stagedBlockCount();
        return c > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) c;
    }
}
