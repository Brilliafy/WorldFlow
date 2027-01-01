package com.cleanroommc.worldflow.pipeline;

import net.minecraft.block.state.IBlockState;
import net.minecraft.entity.Entity;
import net.minecraft.init.Blocks;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.WorldServer;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.biome.BiomeProvider;
import net.minecraft.world.chunk.Chunk;

import com.cleanroommc.worldflow.cascade.staging.CascadeBlockBuffer;

import javax.annotation.Nullable;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

/**
 * An off-world chunk container that represents a chunk progressing through
 * the generation pipeline stages before it is published to the live World.
 */
public class ProtoChunk {

    private final WorldServer world;
    private final int x;
    private final int z;
    private final ChunkPos pos;
    private final long chunkKey;

    private final AtomicReference<ChunkStatus> status = new AtomicReference<>(ChunkStatus.EMPTY);
    private volatile Chunk underlyingChunk;

    /**
     * Sparse Last-Writer-Wins (LWW) precedence table for cross-chunk writes only.
     * Lazy-allocated (zero overhead for interior-only chunks) and cleared on publish.
     * Maps packed local voxel index ((y << 8) | ((z & 15) << 4) | (x & 15)) to
     * [sourceCanonicalRank, writeSeq].
     */
    private java.util.HashMap<Integer, long[]> crossChunkWinners;

    public void clearCrossChunkWinners() {
        java.util.concurrent.locks.ReentrantLock lock = lockOf();
        lock.lock();
        try {
            this.crossChunkWinners = null;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Canonical LWW cross-chunk write: independent of worker completion order or
     * approach direction. If a strictly higher {@code (sourceCanonicalRank, writeSeq)}
     * already wrote this voxel, the stale write is ignored cleanly.
     */
    public boolean setCrossChunkBlockState(BlockPos pos, IBlockState state,
                                           net.minecraft.nbt.NBTTagCompound teNbt,
                                           long sourceCanonicalRank, long writeSeq) {
        if (pos.getY() < 0 || pos.getY() >= 256 || state == null) {
            return false;
        }
        Chunk live = this.underlyingChunk;
        if (worldflow$published(live)) {
            stageBlockWrite(pos, state, teNbt, "PublishedCrossChunkWrite");
            return true;
        }
        java.util.concurrent.locks.ReentrantLock lock = lockOf();
        lock.lock();
        try {
            live = this.underlyingChunk;
            if (worldflow$published(live)) {
                if (!state.getBlock().hasTileEntity(state) && live.getBlockState(pos) == state) {
                    if (!com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView.hasStagedOverlayFor(pos)) {
                        return true;
                    }
                    com.cleanroommc.worldflow.debug.DtForensics.noteRevertBypass(pos, state);
                }
                stageBlockWrite(pos, state, teNbt, "PublishedCrossChunkWrite");
                return true;
            }
            int voxelKey = (pos.getY() << 8) | ((pos.getZ() & 15) << 4) | (pos.getX() & 15);
            if (this.crossChunkWinners == null) {
                this.crossChunkWinners = new java.util.HashMap<>(32);
            }
            long[] prev = this.crossChunkWinners.get(voxelKey);
            boolean allowDtUpgrade = false;
            if (prev != null && !CanonicalOrder.wins(sourceCanonicalRank, writeSeq, prev[0], prev[1])) {
                // Allow DynamicTrees BlockBranch thickness upgrades (e.g. radius 1 -> 8) over
                // replaceable blocks (including Block.isReplaceable plants like BOP deadleafpile
                // whose Material.PLANTS.isReplaceable() is false), leaves, or thinner same-block
                // branches so a higher-canonical-rank neighbor cannot clip a crossing tree trunk
                // into a floating radius-1 skeleton. Also allow rooty dirt over plain soil.
                if (com.cleanroommc.worldflow.debug.DtForensics.isInsideJoCode() && live != null) {
                    if (com.cleanroommc.worldflow.debug.DtForensics.isDtBranchState(state)) {
                        IBlockState existing = live.getBlockState(pos);
                        if (existing.getBlock() == state.getBlock()) {
                            allowDtUpgrade = state.getBlock().getMetaFromState(state)
                                    > existing.getBlock().getMetaFromState(existing);
                        } else {
                            allowDtUpgrade = existing.getMaterial().isReplaceable()
                                    || existing.getBlock().isReplaceable(this.world, pos)
                                    || existing.getBlock().isLeaves(existing, this.world, pos);
                        }
                    } else if (com.cleanroommc.worldflow.debug.DtForensics.isDtRootyState(state)) {
                        IBlockState existing = live.getBlockState(pos);
                        net.minecraft.block.Block blk = existing.getBlock();
                        allowDtUpgrade = blk == net.minecraft.init.Blocks.GRASS
                                || blk == net.minecraft.init.Blocks.DIRT
                                || blk == net.minecraft.init.Blocks.MYCELIUM
                                || blk == net.minecraft.init.Blocks.SAND;
                    }
                }
                if (!allowDtUpgrade) {
                    int dim = (this.world != null && this.world.provider != null) ? this.world.provider.getDimension() : 0;
                    com.cleanroommc.worldflow.debug.DtForensics.noteLwwDrop(
                            dim, pos, state, sourceCanonicalRank, writeSeq, prev[0], prev[1]);
                    return false;
                }
                com.cleanroommc.worldflow.debug.DtForensics.DT_LWW_BRANCH_UPGRADES.incrementAndGet();
            }
            boolean applied = applyBlockWrite(pos, state, teNbt);
            if (applied && !allowDtUpgrade) {
                if (prev != null) {
                    prev[0] = sourceCanonicalRank;
                    prev[1] = writeSeq;
                } else {
                    this.crossChunkWinners.put(voxelKey, new long[]{sourceCanonicalRank, writeSeq});
                }
            }
            return applied;
        } finally {
            lock.unlock();
        }
    }

    public ProtoChunk(WorldServer world, int x, int z) {
        this.world = world;
        this.x = x;
        this.z = z;
        this.pos = new ChunkPos(x, z);
        this.chunkKey = ChunkPos.asLong(x, z);
        this.underlyingChunk = new Chunk(world, x, z);
    }

    public WorldServer getWorld() {
        return this.world;
    }

    public int getX() {
        return this.x;
    }

    public int getZ() {
        return this.z;
    }

    public ChunkPos getChunkPos() {
        return this.pos;
    }

    public long getChunkKey() {
        return this.chunkKey;
    }

    public ChunkStatus getStatus() {
        return this.status.get();
    }

    public void setStatus(ChunkStatus newStatus) {
        this.status.set(newStatus);
    }

    public boolean isAtLeast(ChunkStatus required) {
        return this.status.get().isAtLeast(required);
    }

    /** Thread currently decorating this chunk: its own reads/writes need no locking. */
    private volatile Thread ownerThread;

    public void setOwnerThread(Thread thread) {
        this.ownerThread = thread;
    }

    public void clearOwnerThread(Thread expected) {
        if (this.ownerThread == expected) {
            this.ownerThread = null;
        }
    }

    private boolean ownedByCurrentThread() {
        return this.ownerThread == Thread.currentThread();
    }

    private final ReentrantLock chunkLock = new ReentrantLock();
    private final java.util.concurrent.atomic.AtomicLong chunkVersion = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicInteger writeDepth = new java.util.concurrent.atomic.AtomicInteger();

    private void beginWrite() {
        if (this.writeDepth.getAndIncrement() == 0) {
            this.chunkVersion.incrementAndGet();
        }
    }

    private void endWrite() {
        if (this.writeDepth.decrementAndGet() == 0) {
            this.chunkVersion.incrementAndGet();
        }
    }

    /**
     * One lock per underlying {@link Chunk}, not per ProtoChunk wrapper. A chunk can be
     * wrapped by more than one ProtoChunk (retained cache + a later holder), and two
     * distinct locks would let both threads resize the same palette.
     */
    private ReentrantLock lockOf() {
        Chunk chunk = this.underlyingChunk;
        if (chunk instanceof com.cleanroommc.worldflow.pipeline.IWorldFlowChunk) {
            return ((com.cleanroommc.worldflow.pipeline.IWorldFlowChunk) chunk).worldflow$chunkLock();
        }
        return this.chunkLock;
    }
    private volatile boolean biomesFilled = false;

    public boolean isBiomesFilled() {
        return this.biomesFilled;
    }

    public void setBiomesFilled(boolean filled) {
        this.biomesFilled = filled;
    }

    public void ensureBiomesFilled(com.pg85.otg.forge.world.ForgeWorld world) {
        if (!this.biomesFilled && world != null) {
            // Biome generation is exactly the operation that must be single-owner for a
            // chunk. The old 50ms tryLock timeout fell through to a concurrent fill when
            // two features touched the same neighbour ProtoChunk, producing stray biome
            // cells without changing any blocks. Wait for the owner instead.
            java.util.concurrent.locks.ReentrantLock lock = lockOf();
            lock.lock();
            try {
                if (!this.biomesFilled && this.underlyingChunk != null) {
                    com.cleanroommc.worldflow.pipeline.otg.OTGParallelContext.fillBiomeArray(world, this.underlyingChunk);
                    this.biomesFilled = true;
                }
            } finally {
                lock.unlock();
            }
        }
    }

    public Chunk getChunk() {
        return this.underlyingChunk;
    }

    /**
     * Discards the current block data so the chunk can be regenerated from scratch.
     * Only used by the (rare) main-thread retry path after an off-thread failure;
     * publishing a partially decorated chunk is never allowed.
     */
    public void resetForRegeneration() {
        java.util.concurrent.locks.ReentrantLock lock = lockOf();
        lock.lock();
        try {
            Chunk fresh = new Chunk(this.world, this.x, this.z);
            if (fresh instanceof com.cleanroommc.worldflow.pipeline.IWorldFlowChunk) {
                ((com.cleanroommc.worldflow.pipeline.IWorldFlowChunk) fresh).worldflow$setChunkLock(lock);
            }
            this.underlyingChunk = fresh;
            this.status.set(ChunkStatus.EMPTY);
            this.biomesFilled = false;
            this.ownerThread = null;
            this.crossChunkWinners = null;
            this.writeDepth.set(0);
            if ((this.chunkVersion.get() & 1L) != 0L) {
                this.chunkVersion.incrementAndGet();
            }
        } finally {
            lock.unlock();
        }
    }

    public void setUnderlyingChunk(Chunk chunk) {
        if (chunk == null) {
            return;
        }
        java.util.concurrent.locks.ReentrantLock lock = lockOf();
        lock.lock();
        try {
            Chunk old = this.underlyingChunk;
            if (old != chunk && !worldflow$published(chunk)
                    && chunk instanceof com.cleanroommc.worldflow.pipeline.IWorldFlowChunk) {
                // Keep one stable lock for this logical private chunk slot across replacement.
                // Never mutate the lock of an already-published/live chunk.
                ((com.cleanroommc.worldflow.pipeline.IWorldFlowChunk) chunk).worldflow$setChunkLock(lock);
            }
            this.underlyingChunk = chunk;
        } finally {
            lock.unlock();
        }
    }

    public boolean isPublished() {
        return worldflow$published(this.underlyingChunk);
    }

    private static boolean worldflow$published(Chunk chunk) {
        return chunk instanceof com.cleanroommc.worldflow.pipeline.IWorldFlowChunk
                && ((com.cleanroommc.worldflow.pipeline.IWorldFlowChunk) chunk).worldflow$isPublished();
    }

    public IBlockState getBlockState(BlockPos pos) {
        return getBlockStateFast(pos.getX(), pos.getY(), pos.getZ());
    }

    /**
     * Allocation-free read path used by the worker world view. Skips the extra
     * BlockPos-based {@code Chunk.getBlockState} hop, which was the hottest self
     * frame in the feature stage profile.
     */
    public IBlockState getBlockStateFast(int worldX, int y, int worldZ) {
        if (y < 0 || y >= 256) {
            return Blocks.AIR.getDefaultState();
        }
        Chunk current = this.underlyingChunk;
        if (current != null && !worldflow$published(current)) {
            // Optimistic seqlock read: writers bracket mutations with chunkVersion increments
            // (under the chunk lock). A stable even version proves no writer was mid-mutation.
            for (int attempt = 0; attempt < 2; attempt++) {
                long v = this.chunkVersion.get();
                if ((v & 1L) != 0L) {
                    break;
                }
                try {
                    IBlockState state = current.getBlockState(worldX & 15, y, worldZ & 15);
                    if (this.chunkVersion.get() == v && this.underlyingChunk == current) {
                        return state;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        java.util.concurrent.locks.ReentrantLock lock = lockOf();
        lock.lock();
        try {
            Chunk chunk = this.underlyingChunk;
            if (chunk == null) {
                return Blocks.AIR.getDefaultState();
            }
            return chunk.getBlockState(worldX & 15, y, worldZ & 15);
        } finally {
            lock.unlock();
        }
    }

    /** Optimistic height-map read for worker-side non-published chunks. */
    public int getHeightValueFast(int localX, int localZ) {
        Chunk current = this.underlyingChunk;
        if (current != null && !worldflow$published(current)) {
            for (int attempt = 0; attempt < 2; attempt++) {
                long v = this.chunkVersion.get();
                if ((v & 1L) != 0L) break;
                try {
                    int h = current.getHeightValue(localX, localZ);
                    if (this.chunkVersion.get() == v && this.underlyingChunk == current) {
                        return h;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        java.util.concurrent.locks.ReentrantLock lock = lockOf();
        lock.lock();
        try {
            Chunk chunk = this.underlyingChunk;
            return chunk != null ? chunk.getHeightValue(localX, localZ) : 0;
        } finally {
            lock.unlock();
        }
    }

    public boolean setBlockState(BlockPos pos, IBlockState state) {
        return setBlockState(pos, state, null);
    }

    /**
     * Writes a block and applies the supplied tile-entity NBT (OTG BO3/BO4 metadata).
     * All writes to a chunk that a worker does not own must go through here: the direct
     * {@link Chunk#setBlockState} path corrupts the block-state palette and the
     * tile-entity map when two workers (or a worker and the server thread) overlap.
     */
    public boolean setBlockState(BlockPos pos, IBlockState state, net.minecraft.nbt.NBTTagCompound teNbt) {
        if (pos.getY() < 0 || pos.getY() >= 256 || state == null) {
            return false;
        }
        Chunk live = this.underlyingChunk;
        if (worldflow$published(live)) {
            java.util.concurrent.locks.ReentrantLock pubLock = lockOf();
            pubLock.lock();
            try {
                if (this.underlyingChunk != null && !state.getBlock().hasTileEntity(state)
                        && this.underlyingChunk.getBlockState(pos) == state) {
                    if (!com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView.hasStagedOverlayFor(pos)) {
                        return true;
                    }
                    com.cleanroommc.worldflow.debug.DtForensics.noteRevertBypass(pos, state);
                }
            } finally {
                pubLock.unlock();
            }
            stageBlockWrite(pos, state, teNbt, "PublishedCrossChunkWrite");
            return true;
        }
        if (ownedByCurrentThread() && live != null) {
            // The active stage worker is the exclusive owner of its center chunk:
            // same-phase stride centers are never inside each other's 3x3 stencil and
            // later-phase chunks only start after this chunk's decoration completes.
            return applyBlockWrite(pos, state, teNbt);
        }
        java.util.concurrent.locks.ReentrantLock lock = lockOf();
        lock.lock();
        try {
            live = this.underlyingChunk;
            // Re-check under the lock: PublishManager flips published while holding this lock.
            if (worldflow$published(live)) {
                if (!state.getBlock().hasTileEntity(state) && live.getBlockState(pos) == state) {
                    if (!com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView.hasStagedOverlayFor(pos)) {
                        return true;
                    }
                    com.cleanroommc.worldflow.debug.DtForensics.noteRevertBypass(pos, state);
                }
                stageBlockWrite(pos, state, teNbt, "PublishedCrossChunkWrite");
                return true;
            }
            return applyBlockWrite(pos, state, teNbt);
        } finally {
            lock.unlock();
        }
    }

    private boolean applyBlockWrite(BlockPos pos, IBlockState state, net.minecraft.nbt.NBTTagCompound teNbt) {
        Chunk chunk = this.underlyingChunk;
        if (chunk == null) {
            return false;
        }
        beginWrite();
        try {
        IBlockState oldState = chunk.setBlockState(pos, state);
        if (oldState != null) {
            if (chunk instanceof IWorldFlowChunk) {
                ((IWorldFlowChunk) chunk).worldflow$setPacketDirty(true);
            }
            updateTileEntity(chunk, pos, oldState, state);
            if (teNbt != null) {
                net.minecraft.tileentity.TileEntity te = chunk.getTileEntity(pos, Chunk.EnumCreateEntityType.CHECK);
                if (te == null && state.getBlock().hasTileEntity(state)) {
                    te = state.getBlock().createTileEntity(this.world, state);
                    if (te != null) {
                        te.setWorld(this.world);
                        te.setPos(pos);
                        chunk.addTileEntity(pos, te);
                    }
                }
                if (te != null) {
                    te.readFromNBT(teNbt);
                }
            }
        } else if (teNbt != null && state.getBlock().hasTileEntity(state)) {
            // Chunk.setBlockState returns null when oldState == state, so still apply explicit TE NBT.
            net.minecraft.tileentity.TileEntity te = chunk.getTileEntity(pos, Chunk.EnumCreateEntityType.CHECK);
            if (te == null) {
                te = state.getBlock().createTileEntity(this.world, state);
                if (te != null) {
                    te.setWorld(this.world);
                    te.setPos(pos);
                    chunk.addTileEntity(pos, te);
                }
            }
            if (te != null) {
                te.readFromNBT(teNbt);
                if (chunk instanceof IWorldFlowChunk) {
                    ((IWorldFlowChunk) chunk).worldflow$setPacketDirty(true);
                }
            }
        }
        return oldState != null;
        } finally {
            endWrite();
        }
    }

    /**
     * Stages a block (and its tile entity, if any) for the main-thread flush.
     * Creates the TileEntity eagerly: Roguelike places a chest and immediately calls
     * setLootTable, and a null TE here silently dropped the loot table.
     */
    /**
     * Applies blocks staged for this chunk while holding the same lock as block
     * writers. Without the lock the owner's flush could resize the block-state
     * palette concurrently with a cross-chunk writer.
     */
    public int flushStagedBlocks(net.minecraft.world.WorldServer world) {
        return flushStagedBlocksBefore(world, Long.MAX_VALUE);
    }

    /** Applies only staged writes whose source request order is older than the limit. */
    public int flushStagedBlocksBefore(net.minecraft.world.WorldServer world, long maxSourceOrderExclusive) {
        java.util.concurrent.locks.ReentrantLock lock = lockOf();
        lock.lock();
        try {
            Chunk chunk = this.underlyingChunk;
            if (chunk == null) {
                return 0;
            }
            beginWrite();
            try {
                return CascadeBlockBuffer.INSTANCE.flushChunkBlocksOnlyBefore(world, chunk, maxSourceOrderExclusive);
            } finally {
                endWrite();
            }
        } finally {
            lock.unlock();
        }
    }

    private void stageBlockWrite(BlockPos pos, IBlockState state, String reason) {
        stageBlockWrite(pos, state, null, reason);
    }

    private void stageBlockWrite(BlockPos pos, IBlockState state,
                                 net.minecraft.nbt.NBTTagCompound explicitTeNbt, String reason) {
        if (state.getBlock().hasTileEntity(state)) {
            net.minecraft.tileentity.TileEntity te = state.getBlock().createTileEntity(this.world, state);
            if (te != null) {
                te.setWorld(this.world);
                te.setPos(pos);
                if (explicitTeNbt != null) {
                    te.readFromNBT(explicitTeNbt);
                }
                CascadeBlockBuffer.INSTANCE.stageTileEntity(this.world, pos, te);
            } else {
                CascadeBlockBuffer.INSTANCE.stageTileEntity(this.world, pos, null);
            }
        } else {
            CascadeBlockBuffer.INSTANCE.stageTileEntity(this.world, pos, null);
        }
        // Only carry explicit caller NBT in StagedBlock; never snapshot a blank default TE
        // before the generator calls getTileEntity(pos) to set loot tables or inventory items.
        CascadeBlockBuffer.INSTANCE.stageBlock(this.world, pos, state, explicitTeNbt, reason);
        com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView.recordStagedOverlay(pos, state);
        com.cleanroommc.worldflow.debug.DtForensics.PUB_CROSS_CHUNK_WRITES.incrementAndGet();
        com.cleanroommc.worldflow.debug.DtForensics.noteStageWrite(pos, state, reason);
    }

    public Biome getBiome(BlockPos pos, BiomeProvider provider) {
        java.util.concurrent.locks.ReentrantLock lock = lockOf();
        lock.lock();
        try {
            Chunk chunk = this.underlyingChunk;
            if (chunk != null) {
                Biome b = chunk.getBiome(pos, provider);
                if (b != null) return b;
            }
            Biome b = provider != null ? provider.getBiome(pos) : null;
            return b != null ? b : net.minecraft.init.Biomes.PLAINS;
        } finally {
            lock.unlock();
        }
    }

    public int getHeight(BlockPos pos) {
        java.util.concurrent.locks.ReentrantLock lock = lockOf();
        lock.lock();
        try {
            Chunk chunk = this.underlyingChunk;
            return chunk != null ? chunk.getHeight(pos) : 64;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Emulates the tile-entity side of {@code World.setBlockState} on the private proto
     * chunk. Vanilla {@code Chunk.setBlockState} only swaps the block state; without
     * this, generators that place a chest and immediately call {@code world.getTileEntity}
     * (Roguelike Dungeons loot tables) get null and throw.
     */
    private void updateTileEntity(Chunk chunk, BlockPos pos, IBlockState oldState, IBlockState newState) {
        boolean hadTe = oldState.getBlock().hasTileEntity(oldState);
        boolean hasTe = newState.getBlock().hasTileEntity(newState);
        if (hadTe && (!hasTe || oldState.getBlock() != newState.getBlock())) {
            chunk.removeTileEntity(pos);
        }
        if (hasTe) {
            // Create the TE whenever it is missing, including same-block rewrites
            // (Chunk.setBlockState does not create TEs itself).
            TileEntity existing = chunk.getTileEntity(pos, Chunk.EnumCreateEntityType.CHECK);
            if (existing == null) {
                TileEntity tileEntity = newState.getBlock().createTileEntity(this.world, newState);
                if (tileEntity != null) {
                    tileEntity.setWorld(this.world);
                    tileEntity.setPos(pos);
                    chunk.addTileEntity(pos, tileEntity);
                }
            }
        }
    }

    public TileEntity getTileEntity(BlockPos pos) {
        java.util.concurrent.locks.ReentrantLock lock = lockOf();
        lock.lock();
        try {
            Chunk chunk = this.underlyingChunk;
            return chunk != null ? chunk.getTileEntity(pos, Chunk.EnumCreateEntityType.CHECK) : null;
        } finally {
            lock.unlock();
        }
    }

    public void addTileEntity(BlockPos pos, TileEntity tileEntity) {
        if (tileEntity == null) {
            return;
        }
        java.util.concurrent.locks.ReentrantLock lock = lockOf();
        lock.lock();
        try {
            Chunk live = this.underlyingChunk;
            if (worldflow$published(live)) {
                CascadeBlockBuffer.INSTANCE.stageTileEntity(this.world, pos, tileEntity);
                return;
            }
            IBlockState state = getBlockState(pos);
            if (state == null || !state.getBlock().hasTileEntity(state)) {
                com.cleanroommc.worldflow.WorldFlow.LOGGER.warn("[WorldFlow] ProtoChunk TE Atomicity Guard: Rejected {} at {} because block is {}",
                        tileEntity.getClass().getName(), pos, state != null ? state.getBlock().getRegistryName() : "null");
                com.cleanroommc.worldflow.pipeline.GenerationScheduler.getInstance().guardsBlockedCount.incrementAndGet();
                return;
            }
            if (live != null) {
                beginWrite();
                try {
                    live.addTileEntity(pos, tileEntity);
                } finally {
                    endWrite();
                }
            }
        } finally {
            lock.unlock();
        }
    }

    public void addEntity(Entity entity) {
        if (entity == null) {
            return;
        }
        java.util.concurrent.locks.ReentrantLock lock = lockOf();
        lock.lock();
        try {
            Chunk chunk = this.underlyingChunk;
            if (chunk != null) {
                chunk.addEntity(entity);
            }
        } finally {
            lock.unlock();
        }
    }

    public boolean isTerrainPopulated() {
        Chunk chunk = this.underlyingChunk;
        return chunk != null && chunk.isTerrainPopulated();
    }

    public void setTerrainPopulated(boolean populated) {
        java.util.concurrent.locks.ReentrantLock lock = lockOf();
        lock.lock();
        try {
            Chunk chunk = this.underlyingChunk;
            if (chunk != null) {
                beginWrite();
                try {
                    chunk.setTerrainPopulated(populated);
                } finally {
                    endWrite();
                }
            }
        } finally {
            lock.unlock();
        }
    }

    public boolean isLightPopulated() {
        Chunk chunk = this.underlyingChunk;
        return chunk != null && chunk.isLightPopulated();
    }

    public void setLightPopulated(boolean lightPopulated) {
        java.util.concurrent.locks.ReentrantLock lock = lockOf();
        lock.lock();
        try {
            Chunk chunk = this.underlyingChunk;
            if (chunk != null) {
                beginWrite();
                try {
                    chunk.setLightPopulated(lightPopulated);
                } finally {
                    endWrite();
                }
            }
        } finally {
            lock.unlock();
        }
    }
}
