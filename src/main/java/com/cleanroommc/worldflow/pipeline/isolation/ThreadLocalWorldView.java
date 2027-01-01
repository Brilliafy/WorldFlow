package com.cleanroommc.worldflow.pipeline.isolation;

import com.cleanroommc.worldflow.cascade.staging.CascadeBlockBuffer;
import com.cleanroommc.worldflow.pipeline.GenerationScheduler;
import com.cleanroommc.worldflow.pipeline.ProtoChunk;
import net.minecraft.block.state.IBlockState;
import net.minecraft.init.Biomes;
import net.minecraft.init.Blocks;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.biome.BiomeProvider;
import net.minecraft.world.chunk.Chunk;

import javax.annotation.Nullable;
import java.util.Map;
import java.util.HashMap;

/**
 * Thread-local isolation layer for parallel chunk generation worker threads.
 *
 * <p>When a worker thread generates or populates a chunk, all world queries
 * (getBlockState, setBlockState, getChunk, getBiome, getHeight, getTileEntity)
 * resolve strictly against the thread's local ProtoChunks or already-loaded chunks.</p>
 *
 * <p>Never invokes {@code ChunkProviderServer.provideChunk} or touches live world
 * unloaded state, eliminating cascading chunk generation and cross-thread concurrency races.</p>
 */
public class ThreadLocalWorldView {

    private static final ThreadLocal<GenerationWorkerContext> CURRENT_CONTEXT = new ThreadLocal<>();

    public static class GenerationWorkerContext {
        public final WorldServer world;
        public final ChunkPos centerPos;
        public final ProtoChunk centerProto;
        public final long centerKey;
        /** Direct 3x3 stencil indexed by (dx + 1) * 3 + (dz + 1). Owner thread confined. */
        private final ProtoChunk[] stencil = new ProtoChunk[9];
        /** Out-of-stencil fallback only. Owner thread confined; plain HashMap is sufficient. */
        private final Map<Long, ProtoChunk> overflow = new HashMap<>();
        public final Chunk emptyChunk;
        public final String generatorName;
        /** Canonical request order of the source chunk for deterministic write-log ordering. */
        public final long orderSeq;
        /** Approach-direction-invariant canonical spatial rank for LWW CRDT conflict resolution. */
        public final long sourceCanonicalRank;
        public long localWriteSeq;
        /** True during strict globally-ordered feature stage (routes world.rand to shared ordered stream). */
        public boolean strictFeatureRng;
        private final Map<Long, Chunk> emptyChunks = new HashMap<>();
        /** Lazy per-worker read-your-own-writes overlay for PublishedWorldView/CascadeBlockBuffer writes. */
        private it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<IBlockState> stagedOverlay;
        /** Fast chunk + 16-bit vertical section filter to skip overlay hash probes on clean sections. */
        private long lastStagedChunkKey = Long.MIN_VALUE;
        private int lastStagedSectionMask;
        private boolean hasLastStagedChunkKey;
        private it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap stagedSectionMasks;

        private static long packPos(int x, int y, int z) {
            return (((long) x & 0x3FFFFFFL) << 38) | (((long) y & 0xFFFL) << 26) | ((long) z & 0x3FFFFFFL);
        }

        private static int sectionBit(int y) {
            return (y >= 0 && y < 256) ? (1 << (y >> 4)) : 0x10000;
        }

        public void putStagedOverlay(int x, int y, int z, IBlockState state) {
            if (this.stagedOverlay == null) {
                this.stagedOverlay = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>(256);
            }
            this.stagedOverlay.put(packPos(x, y, z), state);
            long ck = ChunkPos.asLong(x >> 4, z >> 4);
            int bit = sectionBit(y);
            if (!this.hasLastStagedChunkKey) {
                this.lastStagedChunkKey = ck;
                this.lastStagedSectionMask = bit;
                this.hasLastStagedChunkKey = true;
            } else if (ck == this.lastStagedChunkKey) {
                this.lastStagedSectionMask |= bit;
                if (this.stagedSectionMasks != null) {
                    this.stagedSectionMasks.put(ck, this.lastStagedSectionMask);
                }
            } else {
                if (this.stagedSectionMasks == null) {
                    this.stagedSectionMasks = new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap(8);
                    this.stagedSectionMasks.put(this.lastStagedChunkKey, this.lastStagedSectionMask);
                }
                int updated = this.stagedSectionMasks.get(ck) | bit;
                this.stagedSectionMasks.put(ck, updated);
                this.lastStagedChunkKey = ck;
                this.lastStagedSectionMask = updated;
            }
        }

        public int getStagedSectionMask(long chunkKey) {
            if (!this.hasLastStagedChunkKey) {
                return 0;
            }
            if (chunkKey == this.lastStagedChunkKey) {
                return this.lastStagedSectionMask;
            }
            return this.stagedSectionMasks != null ? this.stagedSectionMasks.get(chunkKey) : 0;
        }

        public boolean hasStagedOverlayForChunk(long chunkKey) {
            return getStagedSectionMask(chunkKey) != 0;
        }

        public boolean hasStagedOverlay() {
            return this.hasLastStagedChunkKey;
        }

        public boolean hasStagedOverlayAt(int x, int y, int z) {
            return (getStagedSectionMask(ChunkPos.asLong(x >> 4, z >> 4)) & sectionBit(y)) != 0
                    && this.stagedOverlay != null
                    && this.stagedOverlay.containsKey(packPos(x, y, z));
        }

        @Nullable
        public IBlockState getStagedOverlayUnchecked(int x, int y, int z) {
            return this.stagedOverlay != null ? this.stagedOverlay.get(packPos(x, y, z)) : null;
        }

        @Nullable
        public IBlockState getStagedOverlay(int x, int y, int z) {
            return ((getStagedSectionMask(ChunkPos.asLong(x >> 4, z >> 4)) & sectionBit(y)) != 0 && this.stagedOverlay != null)
                    ? this.stagedOverlay.get(packPos(x, y, z)) : null;
        }

        public GenerationWorkerContext(WorldServer world, ChunkPos centerPos, ProtoChunk centerProto, String generatorName, long orderSeq) {
            this.world = world;
            this.centerPos = centerPos;
            this.centerProto = centerProto;
            this.centerKey = ChunkPos.asLong(centerPos.x, centerPos.z);
            this.generatorName = generatorName;
            this.orderSeq = orderSeq;
            this.sourceCanonicalRank = com.cleanroommc.worldflow.pipeline.CanonicalOrder.key(centerPos.x, centerPos.z);
            this.emptyChunk = new Chunk(world, centerPos.x, centerPos.z);
            if (centerProto != null) {
                this.stencil[4] = centerProto;
            }
        }

        /** Fast, allocation-free neighbourhood lookup: direct 3x3 array, HashMap fallback. */
        public ProtoChunk lookup(long key) {
            if (key == this.centerKey) {
                ProtoChunk center = this.stencil[4];
                return center != null ? center : this.centerProto;
            }
            int cx = (int) key;
            int cz = (int) (key >> 32);
            int dx = cx - this.centerPos.x;
            int dz = cz - this.centerPos.z;
            if (dx >= -1 && dx <= 1 && dz >= -1 && dz <= 1) {
                ProtoChunk p = this.stencil[(dx + 1) * 3 + (dz + 1)];
                if (p != null) {
                    return p;
                }
            }
            return this.overflow.get(key);
        }

        public boolean containsKey(long key) {
            if (key == this.centerKey) {
                return this.centerProto != null || this.stencil[4] != null;
            }
            int cx = (int) key;
            int cz = (int) (key >> 32);
            int dx = cx - this.centerPos.x;
            int dz = cz - this.centerPos.z;
            if (dx >= -1 && dx <= 1 && dz >= -1 && dz <= 1) {
                if (this.stencil[(dx + 1) * 3 + (dz + 1)] != null) {
                    return true;
                }
            }
            return this.overflow.containsKey(key);
        }

        public void putNeighbour(long key, ProtoChunk proto) {
            if (proto == null) {
                return;
            }
            if (key == this.centerKey) {
                this.stencil[4] = proto;
                return;
            }
            int dx = (int) key - this.centerPos.x;
            int dz = (int) (key >> 32) - this.centerPos.z;
            if (dx >= -1 && dx <= 1 && dz >= -1 && dz <= 1) {
                this.stencil[(dx + 1) * 3 + (dz + 1)] = proto;
            } else {
                this.overflow.put(key, proto);
            }
        }

        public void putAllNeighbours(Map<Long, ProtoChunk> neighbours) {
            if (neighbours == null) return;
            for (Map.Entry<Long, ProtoChunk> entry : neighbours.entrySet()) {
                this.putNeighbour(entry.getKey(), entry.getValue());
            }
        }

        public Chunk getOrCreateEmptyChunk(int cx, int cz) {
            long key = ChunkPos.asLong(cx, cz);
            Chunk chunk = this.emptyChunks.get(key);
            if (chunk == null) {
                chunk = new Chunk(this.world, cx, cz);
                this.emptyChunks.put(key, chunk);
            }
            return chunk;
        }

        public void addNeighbour(ProtoChunk protoChunk) {
            if (protoChunk != null) {
                this.putNeighbour(ChunkPos.asLong(protoChunk.getX(), protoChunk.getZ()), protoChunk);
            }
        }

        public void invalidateLookupCache() {
            // Direct stencil lookups need no cache invalidation.
        }
    }

    // ---- Off-thread vanilla-compatible lighting view -------------------------------------
    // Reads/writes of the 3x3 neighbourhood are isolated: the center chunk's light arrays are
    // written in place (it is still unpublished), while the 8 neighbours get reusable private
    // copies of their light nibble arrays + height maps. Main-thread chunks are never touched.
    // When Alfheim-1.6 is installed, its LightingEngine writes directly to unpublished
    // ProtoChunks inside our exclusive r=1 AsyncRegionLock stencil (and guards published
    // borders via queueExternalLightDelta), eliminating the 1 MiB LightCopy memcpy per chunk.
    private static final boolean ALFHEIM_PRESENT = detectAlfheim();

    public static boolean isAlfheimPresent() {
        return ALFHEIM_PRESENT;
    }

    private static boolean detectAlfheim() {
        try {
            Class.forName("dev.redstudio.alfheim.lighting.LightingEngine", false,
                    ThreadLocalWorldView.class.getClassLoader());
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static void queueExternalLightDelta(World world, BlockPos pos, boolean sky, int value) {
        if (world == null || pos == null) return;
        int y = pos.getY();
        if (y < 0 || y >= 256) return;
        GenerationWorkerContext ctx = CURRENT_CONTEXT.get();
        long order = ctx != null ? ctx.sourceCanonicalRank : 0L;
        int cx = pos.getX() >> 4;
        int cz = pos.getZ() >> 4;
        long targetKey = ChunkPos.asLong(cx, cz);
        int compact = ((y >> 4) << 12) | ((y & 15) << 8) | ((pos.getZ() & 15) << 4) | (pos.getX() & 15);
        int packed = (sky ? 0x100000 : 0) | ((value & 15) << 16) | (compact & 0xFFFF);
        queueLightDelta(world, targetKey, order, packed);
    }

    private static final ThreadLocal<LightingState> LIGHTING = new ThreadLocal<>();

    private static final class LightCopy {
        final byte[][] sky = new byte[16][2048];
        final byte[][] block = new byte[16][2048];
        final byte[][] origSky = new byte[16][2048];
        final byte[][] origBlock = new byte[16][2048];
        final boolean[] hasSky = new boolean[16];
        final boolean[] hasBlock = new boolean[16];
        final boolean[] origHasSky = new boolean[16];
        final boolean[] origHasBlock = new boolean[16];
        final int[] heights = new int[256];
        final java.util.BitSet touchedSky = new java.util.BitSet(16 * 4096);
        final java.util.BitSet touchedBlock = new java.util.BitSet(16 * 4096);
        ProtoChunk proto;
        int chunkX;
        int chunkZ;
        boolean valid;

        void copyFrom(Chunk chunk, ProtoChunk proto) {
            this.chunkX = chunk.x;
            this.chunkZ = chunk.z;
            this.proto = proto;
            this.valid = true;
            this.touchedSky.clear();
            this.touchedBlock.clear();
            int[] hm = chunk.getHeightMap();
            if (hm != null && hm.length >= 256) {
                System.arraycopy(hm, 0, this.heights, 0, 256);
            } else {
                java.util.Arrays.fill(this.heights, 0);
            }
            java.util.Arrays.fill(this.hasSky, false);
            java.util.Arrays.fill(this.hasBlock, false);
            java.util.Arrays.fill(this.origHasSky, false);
            java.util.Arrays.fill(this.origHasBlock, false);
            // Absent sections are represented by hasSky/hasBlock=false and initialized lazily
            // from heightmap/zero on first touch; no full-buffer zero/copy per chunk needed.
            net.minecraft.world.chunk.storage.ExtendedBlockStorage[] storage = chunk.getBlockStorageArray();
            if (storage != null) {
                int max = Math.min(16, storage.length);
                for (int sec = 0; sec < max; sec++) {
                    net.minecraft.world.chunk.storage.ExtendedBlockStorage ebs = storage[sec];
                    if (ebs == null) continue;
                    net.minecraft.world.chunk.NibbleArray sky = ebs.getSkyLight();
                    if (sky != null) {
                        System.arraycopy(sky.getData(), 0, this.sky[sec], 0, 2048);
                        System.arraycopy(sky.getData(), 0, this.origSky[sec], 0, 2048);
                        this.hasSky[sec] = true;
                        this.origHasSky[sec] = true;
                    }
                    net.minecraft.world.chunk.NibbleArray block = ebs.getBlockLight();
                    if (block != null) {
                        System.arraycopy(block.getData(), 0, this.block[sec], 0, 2048);
                        System.arraycopy(block.getData(), 0, this.origBlock[sec], 0, 2048);
                        this.hasBlock[sec] = true;
                        this.origHasBlock[sec] = true;
                    }
                }
            }
        }

        private static int compactIndex(int sec, int lx, int ly, int lz) {
            return (sec << 12) | (ly << 8) | (lz << 4) | lx;
        }

        int get(net.minecraft.world.EnumSkyBlock type, BlockPos pos) {
            int y = pos.getY();
            if (y < 0) return 0;
            if (y >= 256) return type == net.minecraft.world.EnumSkyBlock.SKY ? 15 : 0;
            int sec = y >> 4;
            int lx = pos.getX() & 15;
            int ly = y & 15;
            int lz = pos.getZ() & 15;
            boolean present = type == net.minecraft.world.EnumSkyBlock.SKY ? this.hasSky[sec] : this.hasBlock[sec];
            if (!present) {
                if (type == net.minecraft.world.EnumSkyBlock.SKY) {
                    return y >= this.heights[(lz << 4) | lx] ? 15 : 0;
                }
                return 0;
            }
            byte[] data = type == net.minecraft.world.EnumSkyBlock.SKY ? this.sky[sec] : this.block[sec];
            int index = (ly << 8) | (lz << 4) | lx;
            int b = data[index >> 1] & 0xFF;
            return (index & 1) == 0 ? (b & 15) : ((b >> 4) & 15);
        }

        private void ensureSectionInitialized(boolean skyType, int sec) {
            if (skyType && !this.hasSky[sec]) {
                byte[] data = this.sky[sec];
                for (int lx = 0; lx < 16; lx++) {
                    for (int lz = 0; lz < 16; lz++) {
                        int h = this.heights[(lz << 4) | lx];
                        for (int ly = 0; ly < 16; ly++) {
                            int y = (sec << 4) + ly;
                            int v = y >= h ? 15 : 0;
                            int index = (ly << 8) | (lz << 4) | lx;
                            int bi = index >> 1;
                            int cur = data[bi] & 0xFF;
                            if ((index & 1) == 0) data[bi] = (byte) ((cur & 0xF0) | v);
                            else data[bi] = (byte) ((cur & 0x0F) | (v << 4));
                        }
                    }
                }
                this.hasSky[sec] = true;
            } else if (!skyType && !this.hasBlock[sec]) {
                java.util.Arrays.fill(this.block[sec], (byte) 0);
                this.hasBlock[sec] = true;
            }
        }

        void set(net.minecraft.world.EnumSkyBlock type, BlockPos pos, int value) {
            int y = pos.getY();
            if (y < 0 || y >= 256) return;
            int sec = y >> 4;
            int lx = pos.getX() & 15;
            int ly = y & 15;
            int lz = pos.getZ() & 15;
            boolean skyType = type == net.minecraft.world.EnumSkyBlock.SKY;
            ensureSectionInitialized(skyType, sec);
            byte[] data = skyType ? this.sky[sec] : this.block[sec];
            int index = (ly << 8) | (lz << 4) | lx;
            int bi = index >> 1;
            int cur = data[bi] & 0xFF;
            if ((index & 1) == 0) {
                data[bi] = (byte) ((cur & 0xF0) | (value & 15));
            } else {
                data[bi] = (byte) ((cur & 0x0F) | ((value & 15) << 4));
            }
            if (type == net.minecraft.world.EnumSkyBlock.SKY) {
                this.hasSky[sec] = true;
                this.touchedSky.set(compactIndex(sec, lx, ly, lz));
            } else {
                this.hasBlock[sec] = true;
                this.touchedBlock.set(compactIndex(sec, lx, ly, lz));
            }
        }

        void setCompact(boolean skyType, int compact, int value) {
            int sec = compact >>> 12;
            int ly = (compact >>> 8) & 15;
            int lz = (compact >>> 4) & 15;
            int lx = compact & 15;
            ensureSectionInitialized(skyType, sec);
            byte[] data = skyType ? this.sky[sec] : this.block[sec];
            int index = (ly << 8) | (lz << 4) | lx;
            int bi = index >> 1;
            int cur = data[bi] & 0xFF;
            if ((index & 1) == 0) data[bi] = (byte) ((cur & 0xF0) | (value & 15));
            else data[bi] = (byte) ((cur & 0x0F) | ((value & 15) << 4));
            if (skyType) this.hasSky[sec] = true; else this.hasBlock[sec] = true;
        }

        int getCompact(boolean skyType, int compact) {
            int sec = compact >>> 12;
            int ly = (compact >>> 8) & 15;
            int lz = (compact >>> 4) & 15;
            int lx = compact & 15;
            boolean present = skyType ? this.hasSky[sec] : this.hasBlock[sec];
            if (!present) return 0;
            byte[] data = skyType ? this.sky[sec] : this.block[sec];
            int index = (ly << 8) | (lz << 4) | lx;
            int b = data[index >> 1] & 0xFF;
            return (index & 1) == 0 ? (b & 15) : ((b >> 4) & 15);
        }

        private void ensureOrigInitialized(boolean skyType, int sec) {
            if (skyType && !this.origHasSky[sec]) {
                byte[] data = this.origSky[sec];
                for (int lx = 0; lx < 16; lx++) {
                    for (int lz = 0; lz < 16; lz++) {
                        int h = this.heights[(lz << 4) | lx];
                        for (int ly = 0; ly < 16; ly++) {
                            int y = (sec << 4) + ly;
                            int v = y >= h ? 15 : 0;
                            int index = (ly << 8) | (lz << 4) | lx;
                            int bi = index >> 1;
                            int cur = data[bi] & 0xFF;
                            if ((index & 1) == 0) data[bi] = (byte) ((cur & 0xF0) | v);
                            else data[bi] = (byte) ((cur & 0x0F) | (v << 4));
                        }
                    }
                }
                this.origHasSky[sec] = true;
            } else if (!skyType && !this.origHasBlock[sec]) {
                java.util.Arrays.fill(this.origBlock[sec], (byte) 0);
                this.origHasBlock[sec] = true;
            }
        }

        void applyOverlayToOrig(boolean skyType, int compact, int value) {
            setCompact(skyType, compact, value);
            int sec = compact >>> 12;
            int ly = (compact >>> 8) & 15;
            int lz = (compact >>> 4) & 15;
            int lx = compact & 15;
            ensureOrigInitialized(skyType, sec);
            byte[] data = skyType ? this.origSky[sec] : this.origBlock[sec];
            int index = (ly << 8) | (lz << 4) | lx;
            int bi = index >> 1;
            int cur = data[bi] & 0xFF;
            if ((index & 1) == 0) data[bi] = (byte) ((cur & 0xF0) | (value & 15));
            else data[bi] = (byte) ((cur & 0x0F) | ((value & 15) << 4));
            if (skyType) { this.hasSky[sec] = true; this.origHasSky[sec] = true; }
            else { this.hasBlock[sec] = true; this.origHasBlock[sec] = true; }
        }
    }

    /**
     * Compact primitive-array per-chunk cross-chunk light delta buffer.
     * Packs (sky << 20) | (value << 16) | (compact & 0xFFFF) into a single int (~12 B/delta
     * vs ~90 B/delta for boxed LightDelta + Long + ConcurrentSkipListMap.Node) and supports
     * atomic CHM compute/remove with zero lost updates.
     */
    private static final class LightDeltaBuffer {
        private static final int MAX_DELTAS_PER_CHUNK = 16384;
        long[] sourceRanks = new long[32];
        int[] packed = new int[32];
        int size = 0;

        void add(long sourceRank, int packedVal) {
            int voxelKey = packedVal & 0x10FFFF; // (sky << 20) | compact
            // Fast tail coalescing for matching (sourceRank, sky, compact).
            if (this.size > 0 && this.sourceRanks[this.size - 1] == sourceRank
                    && (this.packed[this.size - 1] & 0x10FFFF) == voxelKey) {
                this.packed[this.size - 1] = packedVal;
                return;
            }
            if (this.size >= MAX_DELTAS_PER_CHUNK) {
                return;
            }
            if (this.size == this.packed.length) {
                int next = this.size < 1024 ? this.size << 1 : Math.min(MAX_DELTAS_PER_CHUNK, this.size + (this.size >> 1));
                if (next <= this.size) {
                    return;
                }
                this.sourceRanks = java.util.Arrays.copyOf(this.sourceRanks, next);
                this.packed = java.util.Arrays.copyOf(this.packed, next);
            }
            int idx = this.size++;
            this.sourceRanks[idx] = sourceRank;
            this.packed[idx] = packedVal;
        }

        /** Sort indices in ascending canonical sourceRank order (stable for equal rank). */
        int[] sortedOrder() {
            int n = this.size;
            int[] idx = new int[n];
            boolean sorted = true;
            for (int i = 0; i < n; i++) {
                idx[i] = i;
                if (i > 0 && this.sourceRanks[i] < this.sourceRanks[i - 1]) {
                    sorted = false;
                }
            }
            if (!sorted) {
                // Insertion sort for small buffers, merge/TimSort otherwise.
                if (n <= 64) {
                    for (int i = 1; i < n; i++) {
                        int cur = idx[i];
                        long curR = this.sourceRanks[cur];
                        int j = i - 1;
                        while (j >= 0 && this.sourceRanks[idx[j]] > curR) {
                            idx[j + 1] = idx[j];
                            j--;
                        }
                        idx[j + 1] = cur;
                    }
                } else {
                    Integer[] boxed = new Integer[n];
                    for (int i = 0; i < n; i++) boxed[i] = idx[i];
                    final long[] r = this.sourceRanks;
                    java.util.Arrays.sort(boxed, (a, b) -> {
                        int c = Long.compare(r[a], r[b]);
                        return c != 0 ? c : Integer.compare(a, b);
                    });
                    for (int i = 0; i < n; i++) idx[i] = boxed[i];
                }
            }
            return idx;
        }
    }

    private static final class LightingState {
        final LightCopy[] slots = new LightCopy[8];
        WorldServer world;
        Chunk centerChunk;
        int centerChunkX;
        int centerChunkZ;
        long centerOrder;
        boolean active;

        int[] drainedSkySeeds = new int[64];
        int[] drainedSkyVals = new int[64];
        int drainedSkyCount;
        int drainedSkyIncomingEdges;
        int[] drainedBlockSeeds = new int[64];
        int[] drainedBlockVals = new int[64];
        int drainedBlockCount;
        int drainedBlockIncomingEdges;

        void clearDrainedSeeds() {
            this.drainedSkyCount = 0;
            this.drainedSkyIncomingEdges = 0;
            this.drainedBlockCount = 0;
            this.drainedBlockIncomingEdges = 0;
        }

        void addDrainedSeed(boolean sky, int compact, int val) {
            int lx = compact & 15;
            int lz = (compact >>> 4) & 15;
            int edge = 0;
            if (lx == 0) edge |= 1;
            else if (lx == 15) edge |= 2;
            if (lz == 0) edge |= 4;
            else if (lz == 15) edge |= 8;
            if (sky) {
                if (this.drainedSkyCount >= this.drainedSkySeeds.length) {
                    int next = this.drainedSkySeeds.length << 1;
                    this.drainedSkySeeds = java.util.Arrays.copyOf(this.drainedSkySeeds, next);
                    this.drainedSkyVals = java.util.Arrays.copyOf(this.drainedSkyVals, next);
                }
                this.drainedSkySeeds[this.drainedSkyCount] = compact;
                this.drainedSkyVals[this.drainedSkyCount] = val;
                this.drainedSkyCount++;
                this.drainedSkyIncomingEdges |= edge;
            } else {
                if (this.drainedBlockCount >= this.drainedBlockSeeds.length) {
                    int next = this.drainedBlockSeeds.length << 1;
                    this.drainedBlockSeeds = java.util.Arrays.copyOf(this.drainedBlockSeeds, next);
                    this.drainedBlockVals = java.util.Arrays.copyOf(this.drainedBlockVals, next);
                }
                this.drainedBlockSeeds[this.drainedBlockCount] = compact;
                this.drainedBlockVals[this.drainedBlockCount] = val;
                this.drainedBlockCount++;
                this.drainedBlockIncomingEdges |= edge;
            }
        }

        void end() {
            this.active = false;
            this.world = null;
            this.centerChunk = null;
            clearDrainedSeeds();
            for (LightCopy c : this.slots) {
                c.valid = false;
                c.proto = null;
            }
        }

        LightingState() {
            for (int i = 0; i < this.slots.length; i++) {
                this.slots[i] = new LightCopy();
            }
        }

        void begin(WorldServer world, ProtoChunk center, GenerationWorkerContext ctx, long orderSeq) {
            this.world = world;
            this.centerChunk = center != null ? center.getChunk() : ctx.centerProto.getChunk();
            this.centerChunkX = ctx.centerPos.x;
            this.centerChunkZ = ctx.centerPos.z;
            this.centerOrder = orderSeq;
            this.active = true;
        clearDrainedSeeds();
        if (ALFHEIM_PRESENT) {
            // Capture pending cross-chunk light deltas targeting centerChunk; they are flooded
            // into centerChunk right after checkLight() + Alfheim processAllForWorker().
            drainPendingLightDeltasToCenter(this, world, this.centerChunkX, this.centerChunkZ);
            for (LightCopy c : this.slots) {
                c.valid = false;
                c.proto = null;
            }
            return;
        }
        drainPendingLightDeltasToCenter(this, world, this.centerChunkX, this.centerChunkZ);
            int slot = 0;
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    if (dx == 0 && dz == 0) continue;
                    LightCopy copy = this.slots[slot++];
                    int nx = this.centerChunkX + dx;
                    int nz = this.centerChunkZ + dz;
                    long key = ChunkPos.asLong(nx, nz);
                    ProtoChunk p = ctx.lookup(key);
                    if (p == null) {
                        p = GenerationScheduler.getInstance().getProtoChunkAny(this.world, key);
                    }
                    Chunk source = p != null ? p.getChunk() : PublishedChunkMirror.get(world, nx, nz);
                    if (source != null) {
                        java.util.concurrent.locks.ReentrantLock lock = chunkLock(source);
                        if (lock != null) lock.lock();
                        try {
                            // Snapshot + pending-delta overlay must be atomic against main-thread
                            // applyPendingLightDeltas(), which updates the same chunk under this lock
                            // and then drops the per-chunk pending map.
                            copy.copyFrom(source, p);
                            applyPendingToCopy(world, key, orderSeq, copy);
                        } finally {
                            if (lock != null) lock.unlock();
                        }
                    } else {
                        copy.valid = false;
                        copy.proto = p;
                        copy.chunkX = nx;
                        copy.chunkZ = nz;
                    }
                }
            }
        }

        LightCopy copyFor(int cx, int cz) {
            int dx = cx - this.centerChunkX;
            int dz = cz - this.centerChunkZ;
            if (dx < -1 || dx > 1 || dz < -1 || dz > 1 || (dx == 0 && dz == 0)) {
                return null;
            }
            int slot = 0;
            for (int ox = -1; ox <= 1; ox++) {
                for (int oz = -1; oz <= 1; oz++) {
                    if (ox == 0 && oz == 0) continue;
                    if (ox == dx && oz == dz) {
                        LightCopy c = this.slots[slot];
                        return c.valid ? c : null;
                    }
                    slot++;
                }
            }
            return null;
        }
    }

    // Pending cross-chunk light deltas: target chunk -> compact primitive buffer.
    // All adds and drains go through CHM.compute / computeIfPresent to prevent lost updates.
    private static final int MAX_PENDING_LIGHT_CHUNKS = 16384;
    private static final java.util.concurrent.ConcurrentHashMap<World,
            java.util.concurrent.ConcurrentHashMap<Long, LightDeltaBuffer>>
            PENDING_LIGHT_DELTAS = new java.util.concurrent.ConcurrentHashMap<>();

    private static void queueLightDelta(World world, long targetChunkKey, long sourceRank, int packedVal) {
        java.util.concurrent.ConcurrentHashMap<Long, LightDeltaBuffer> worldMap =
                PENDING_LIGHT_DELTAS.computeIfAbsent(world, w -> new java.util.concurrent.ConcurrentHashMap<>());
        // Soft bound on long-running sessions / elytra exploration: prune entries for unloaded chunks only.
        if (worldMap.size() > MAX_PENDING_LIGHT_CHUNKS) {
            java.util.Iterator<Long> it = worldMap.keySet().iterator();
            int pruned = 0;
            while (it.hasNext() && pruned < 256) {
                long k = it.next();
                int cx = (int) k;
                int cz = (int) (k >> 32);
                if (PublishedChunkMirror.get(world, cx, cz) == null
                        && com.cleanroommc.worldflow.pipeline.GenerationScheduler.getInstance().getProtoChunkAny(world, k) == null) {
                    it.remove();
                    pruned++;
                }
            }
        }
        if (!worldMap.containsKey(targetChunkKey) && worldMap.size() >= MAX_PENDING_LIGHT_CHUNKS) {
            return;
        }
        worldMap.compute(targetChunkKey, (k, buf) -> {
            if (buf == null) {
                buf = new LightDeltaBuffer();
            }
            buf.add(sourceRank, packedVal);
            return buf;
        });
    }

    private static LightDeltaBuffer drainLightDeltaBuffer(World world, long chunkKey) {
        java.util.concurrent.ConcurrentHashMap<Long, LightDeltaBuffer> worldMap = PENDING_LIGHT_DELTAS.get(world);
        if (worldMap == null) {
            return null;
        }
        final LightDeltaBuffer[] out = new LightDeltaBuffer[1];
        worldMap.computeIfPresent(chunkKey, (k, buf) -> {
            out[0] = buf;
            return null;
        });
        return out[0];
    }

    private static void applyPendingToCopy(World world, long chunkKey, long maxSourceOrderExclusive, LightCopy copy) {
        java.util.concurrent.ConcurrentHashMap<Long, LightDeltaBuffer> worldMap = PENDING_LIGHT_DELTAS.get(world);
        if (worldMap == null) return;
        worldMap.computeIfPresent(chunkKey, (k, buf) -> {
            int[] order = buf.sortedOrder();
            for (int i = 0; i < order.length; i++) {
                int idx = order[i];
                if (buf.sourceRanks[idx] >= maxSourceOrderExclusive) {
                    continue;
                }
                int pv = buf.packed[idx];
                copy.applyOverlayToOrig((pv & 0x100000) != 0, pv & 0xFFFF, (pv >>> 16) & 15);
            }
            return buf;
        });
    }

    private static void collectAndCommitLightingDeltas(LightingState state) {
        if (state == null || state.world == null) return;
        WorldServer world = state.world;
        int wfDirect = 0, wfQueued = 0;
        for (LightCopy copy : state.slots) {
            if (!copy.valid) continue;
            long targetKey = ChunkPos.asLong(copy.chunkX, copy.chunkZ);
            boolean directlyApplied = false;
            Chunk targetChunk = copy.proto != null ? copy.proto.getChunk() : null;
            boolean unpublished = targetChunk != null
                    && !(targetChunk instanceof com.cleanroommc.worldflow.pipeline.IWorldFlowChunk
                    && ((com.cleanroommc.worldflow.pipeline.IWorldFlowChunk) targetChunk).worldflow$isPublished());
            if (unpublished) {
                com.cleanroommc.worldflow.pipeline.WorldFlowAssertions.check(
                        !GenerationScheduler.getInstance().isChunkFeatureWriterActive(copy.chunkX, copy.chunkZ),
                        "M5 lighting would mutate a neighbor proto with active feature writer [" + copy.chunkX + "," + copy.chunkZ + "]");
            }
            java.util.concurrent.locks.ReentrantLock targetLock = unpublished ? chunkLock(targetChunk) : null;
            if (unpublished && targetLock != null) targetLock.lock();
            try {
                for (int type = 0; type < 2; type++) {
                    boolean sky = type == 1;
                    java.util.BitSet touched = sky ? copy.touchedSky : copy.touchedBlock;
                    byte[][] orig = sky ? copy.origSky : copy.origBlock;
                    if (touched.isEmpty()) continue;
                    for (int compact = touched.nextSetBit(0); compact >= 0; compact = touched.nextSetBit(compact + 1)) {
                        int sec = compact >>> 12;
                        int ly = (compact >>> 8) & 15;
                        int lz = (compact >>> 4) & 15;
                        int lx = compact & 15;
                        int index = (ly << 8) | (lz << 4) | lx;
                        int bi = index >> 1;
                        boolean origPresent = sky ? copy.origHasSky[sec] : copy.origHasBlock[sec];
                        int oldVal;
                        if (origPresent) {
                            int oldB = orig[sec][bi] & 0xFF;
                            oldVal = (index & 1) == 0 ? (oldB & 15) : ((oldB >> 4) & 15);
                        } else if (sky) {
                            oldVal = ((sec << 4) + ly) >= copy.heights[(lz << 4) | lx] ? 15 : 0;
                        } else {
                            oldVal = 0;
                        }
                        int newVal = copy.getCompact(sky, compact);
                        if (oldVal == newVal) continue;
                        if (unpublished && targetChunk != null) {
                            net.minecraft.util.math.BlockPos pos = new net.minecraft.util.math.BlockPos(
                                    (copy.chunkX << 4) + lx, (sec << 4) + ly, (copy.chunkZ << 4) + lz);
                            targetChunk.setLightFor(sky ? net.minecraft.world.EnumSkyBlock.SKY : net.minecraft.world.EnumSkyBlock.BLOCK, pos, newVal);
                            directlyApplied = true;
                            wfDirect++;
                        } else {
                            int pv = (sky ? 0x100000 : 0) | ((newVal & 15) << 16) | (compact & 0xFFFF);
                            queueLightDelta(world, targetKey, state.centerOrder, pv);
                            wfQueued++;
                        }
                    }
                }
                if (unpublished && targetChunk != null && directlyApplied) {
                    targetChunk.markDirty();
                }
            } finally {
                if (targetLock != null) targetLock.unlock();
            }
        }
        if (wfDirect > 0 || wfQueued > 0) {
            com.cleanroommc.worldflow.debug.WorldFlowTrace.log("LIGHT_DELTAS",
                    "x", state.centerChunkX, "z", state.centerChunkZ, "orderSeq", state.centerOrder,
                    "direct", wfDirect, "queued", wfQueued);
        }
    }

    private static final long LIGHT_DELTA_TICK_BUDGET_NANOS = 2_000_000L;

    private static boolean applyPendingLightDeltasToChunk(WorldServer world, long chunkKey, Chunk chunk, int cx, int cz) {
        return applyPendingLightDeltasToChunk(world, chunkKey, chunk, cx, cz, true);
    }

    private static boolean applyPendingLightDeltasToChunk(WorldServer world, long chunkKey, Chunk chunk, int cx, int cz,
            boolean propagate) {
        LightDeltaBuffer buf = drainLightDeltaBuffer(world, chunkKey);
        if (buf == null || buf.size == 0) return false;

        // Deduplicate per-voxel updates in strictly ascending canonical sourceRank order:
        // keep latest winning value per (sky, compactPos).
        java.util.HashMap<Integer, Integer> dedup = new java.util.HashMap<>();
        int rawCount = buf.size;
        int[] order = buf.sortedOrder();
        int sources = 0;
        long prevRank = Long.MIN_VALUE;
        for (int i = 0; i < order.length; i++) {
            int idx = order[i];
            long rank = buf.sourceRanks[idx];
            if (i == 0 || rank != prevRank) {
                sources++;
                prevRank = rank;
            }
            int pv = buf.packed[idx];
            int k = pv & 0x10FFFF; // (sky << 20) | compact
            dedup.put(k, (pv >>> 16) & 15);
        }
        if (dedup.isEmpty()) return false;

        int skyCount = 0;
        int blkCount = 0;
        for (Integer k : dedup.keySet()) {
            if ((k & 0x100000) != 0) skyCount++;
            else blkCount++;
        }

        boolean anyChanged = false;
        // Propagate light outside chunkLock using Starlight-style zero-allocation FlatLightPropagator
        // WITHOUT pre-overwriting nibbles so darkening BFS observes the true oldLevel.
        if (propagate && world.isCallingFromMinecraftThread()) {
            int[] skyPacked = skyCount > 0 ? new int[skyCount] : null;
            int[] skyVals = skyCount > 0 ? new int[skyCount] : null;
            int[] blkPacked = blkCount > 0 ? new int[blkCount] : null;
            int[] blkVals = blkCount > 0 ? new int[blkCount] : null;
            int si = 0, bi = 0;
            for (java.util.Map.Entry<Integer, Integer> e : dedup.entrySet()) {
                int k = e.getKey();
                int compact = k & 0xFFFF;
                int val = e.getValue() & 15;
                if ((k & 0x100000) != 0) {
                    skyPacked[si] = compact;
                    skyVals[si] = val;
                    si++;
                } else {
                    blkPacked[bi] = compact;
                    blkVals[bi] = val;
                    bi++;
                }
            }
            int[] dirtyMasks = new int[9];
            if (skyCount > 0) {
                boolean skyOk;
                try {
                    skyOk = com.cleanroommc.worldflow.pipeline.lighting.FlatLightPropagator.propagate(
                            world, cx, cz, skyPacked, skyVals, skyCount, true, dirtyMasks);
                } catch (Throwable ignored) {
                    skyOk = false;
                }
                if (skyOk) {
                    for (int slot = 0; slot < 9; slot++) {
                        int m = dirtyMasks[slot];
                        if (m != 0) {
                            anyChanged = true;
                            int nx = cx + (slot / 3 - 1);
                            int nz = cz + (slot % 3 - 1);
                            com.cleanroommc.worldflow.pipeline.PublishManager.INSTANCE.enqueueLightResend(world, nx, nz, m);
                        }
                    }
                } else {
                    int fallbackMask = applyDirectAndFallback(world, chunk, cx, cz, skyPacked, skyVals, skyCount, true);
                    if (fallbackMask != 0) {
                        anyChanged = true;
                        com.cleanroommc.worldflow.pipeline.PublishManager.INSTANCE.enqueueLightResend(world, cx, cz, fallbackMask);
                    }
                }
            }
            if (blkCount > 0) {
                boolean blkOk;
                try {
                    blkOk = com.cleanroommc.worldflow.pipeline.lighting.FlatLightPropagator.propagate(
                            world, cx, cz, blkPacked, blkVals, blkCount, false, dirtyMasks);
                } catch (Throwable ignored) {
                    blkOk = false;
                }
                if (blkOk) {
                    for (int slot = 0; slot < 9; slot++) {
                        int m = dirtyMasks[slot];
                        if (m != 0) {
                            anyChanged = true;
                            int nx = cx + (slot / 3 - 1);
                            int nz = cz + (slot % 3 - 1);
                            com.cleanroommc.worldflow.pipeline.PublishManager.INSTANCE.enqueueLightResend(world, nx, nz, m);
                        }
                    }
                } else {
                    int fallbackMask = applyDirectAndFallback(world, chunk, cx, cz, blkPacked, blkVals, blkCount, false);
                    if (fallbackMask != 0) {
                        anyChanged = true;
                        com.cleanroommc.worldflow.pipeline.PublishManager.INSTANCE.enqueueLightResend(world, cx, cz, fallbackMask);
                    }
                }
            }
        } else {
            java.util.concurrent.locks.ReentrantLock lock = chunkLock(chunk);
            if (lock != null) lock.lock();
            try {
                boolean changed = false;
                for (java.util.Map.Entry<Integer, Integer> e : dedup.entrySet()) {
                    int k = e.getKey();
                    boolean sky = (k & 0x100000) != 0;
                    int compact = k & 0xFFFF;
                    int value = e.getValue();
                    int sec = compact >>> 12;
                    int ly = (compact >>> 8) & 15;
                    int lz = (compact >>> 4) & 15;
                    int lx = compact & 15;
                    net.minecraft.util.math.BlockPos pos = new net.minecraft.util.math.BlockPos(
                            (cx << 4) + lx, (sec << 4) + ly, (cz << 4) + lz);
                    net.minecraft.world.EnumSkyBlock type = sky
                            ? net.minecraft.world.EnumSkyBlock.SKY : net.minecraft.world.EnumSkyBlock.BLOCK;
                    if (chunk.getLightFor(type, pos) != value) {
                        chunk.setLightFor(type, pos, value);
                        changed = true;
                    }
                }
                if (changed) {
                    chunk.markDirty();
                    anyChanged = true;
                }
            } finally {
                if (lock != null) lock.unlock();
            }
        }
        com.cleanroommc.worldflow.debug.WorldFlowTrace.log("LIGHT_APPLY", "x", cx, "z", cz,
                "deltas", dedup.size(), "raw", rawCount, "sources", sources, "propagated", propagate);
        return anyChanged;
    }

    private static int applyDirectAndFallback(WorldServer world, Chunk chunk, int cx, int cz,
                                              int[] packed, int[] vals, int count, boolean sky) {
        int mask = 0;
        net.minecraft.world.EnumSkyBlock type = sky
                ? net.minecraft.world.EnumSkyBlock.SKY : net.minecraft.world.EnumSkyBlock.BLOCK;
        java.util.concurrent.locks.ReentrantLock lock = chunkLock(chunk);
        if (lock != null) lock.lock();
        try {
            boolean changed = false;
            for (int i = 0; i < count; i++) {
                int compact = packed[i];
                int sec = compact >>> 12;
                int ly = (compact >>> 8) & 15;
                int lz = (compact >>> 4) & 15;
                int lx = compact & 15;
                net.minecraft.util.math.BlockPos pos = new net.minecraft.util.math.BlockPos(
                        (cx << 4) + lx, (sec << 4) + ly, (cz << 4) + lz);
                if (chunk.getLightFor(type, pos) != vals[i]) {
                    chunk.setLightFor(type, pos, vals[i]);
                    mask |= (1 << sec);
                    changed = true;
                }
            }
            if (changed) {
                chunk.markDirty();
            }
        } finally {
            if (lock != null) lock.unlock();
        }
        for (int i = 0; i < count; i++) {
            int compact = packed[i];
            int sec = compact >>> 12;
            int ly = (compact >>> 8) & 15;
            int lz = (compact >>> 4) & 15;
            int lx = compact & 15;
            net.minecraft.util.math.BlockPos pos = new net.minecraft.util.math.BlockPos(
                    (cx << 4) + lx, (sec << 4) + ly, (cz << 4) + lz);
            try {
                world.checkLightFor(type, pos);
                world.notifyLightSet(pos);
            } catch (Throwable ignored) {
            }
        }
        return mask;
    }

    /**
     * Synchronously applies and propagates any already-queued cross-chunk light deltas for
     * {@code chunk} right before its initial {@code SPacketChunkData} is dispatched to clients.
     *
     * @return true if light nibbles changed (caller should invalidate any stale pre-encoded packet)
     */
    public static boolean applyPendingLightDeltasBeforeSend(WorldServer world, Chunk chunk) {
        if (world == null || chunk == null) {
            return false;
        }
        java.util.concurrent.ConcurrentHashMap<Long, LightDeltaBuffer> worldMap = PENDING_LIGHT_DELTAS.get(world);
        if (worldMap == null) {
            return false;
        }
        long key = ChunkPos.asLong(chunk.x, chunk.z);
        if (!worldMap.containsKey(key)) {
            return false;
        }
        return applyPendingLightDeltasToChunk(world, key, chunk, chunk.x, chunk.z, true);
    }

    /** Apply queued cross-chunk light updates to one unloading chunk before it is serialized. */
    public static void applyPendingLightDeltasForChunk(WorldServer world, Chunk chunk) {
        if (world == null || chunk == null) return;
        long key = ChunkPos.asLong(chunk.x, chunk.z);
        applyPendingLightDeltasToChunk(world, key, chunk, chunk.x, chunk.z, false);
    }

    /** Called on the main server thread to apply and propagate queued cross-chunk light updates. */
    public static void applyPendingLightDeltas(WorldServer world) {
        if (world == null) return;
        java.util.concurrent.ConcurrentHashMap<Long, LightDeltaBuffer> worldMap = PENDING_LIGHT_DELTAS.get(world);
        if (worldMap == null || worldMap.isEmpty()) return;
        long startNanos = System.nanoTime();
        java.util.ArrayList<Long> keys = new java.util.ArrayList<>(worldMap.keySet());
        keys.sort(Long::compare);
        for (long chunkKey : keys) {
            int cx = (int) chunkKey;
            int cz = (int) (chunkKey >> 32);
            Chunk chunk = world.getChunkProvider().getLoadedChunk(cx, cz);
            if (chunk == null) continue;
            applyPendingLightDeltasToChunk(world, chunkKey, chunk, cx, cz, true);
            if (System.nanoTime() - startNanos >= LIGHT_DELTA_TICK_BUDGET_NANOS) {
                break;
            }
        }
        if (worldMap.isEmpty()) {
            PENDING_LIGHT_DELTAS.remove(world, worldMap);
        }
    }

    public static void clearPendingLightDeltas(WorldServer world) {
        if (world != null) {
            PENDING_LIGHT_DELTAS.remove(world);
        }
    }

    public static void clearAllPendingLightDeltas() {
        PENDING_LIGHT_DELTAS.clear();
    }

    private static LightingState activeLighting() {
        LightingState state = LIGHTING.get();
        return state != null && state.active ? state : null;
    }

    public static boolean isLighting() {
        return activeLighting() != null;
    }

    public static boolean beginLighting(WorldServer world, ProtoChunk center) {
        return beginLighting(world, center, 0L);
    }

    public static boolean beginLighting(WorldServer world, ProtoChunk center, long centerOrder) {
        GenerationWorkerContext ctx = CURRENT_CONTEXT.get();
        if (ctx == null || center == null) return false;
        LightingState state = LIGHTING.get();
        if (state == null) {
            state = new LightingState();
            LIGHTING.set(state);
        }
        state.begin(world, center, ctx, centerOrder);
        return true;
    }

    public static void commitAndEndLighting() {
        LightingState state = LIGHTING.get();
        if (state != null && state.active) {
            if (!ALFHEIM_PRESENT) {
                collectAndCommitLightingDeltas(state);
            }
            state.end();
        }
    }

    public static void endLighting() {
        LightingState state = LIGHTING.get();
        if (state != null) {
            state.end();
        }
    }

    public static boolean isChunkLoadedFast(World world, int cx, int cz) {
        GenerationWorkerContext ctx = CURRENT_CONTEXT.get();
        if (ctx == null) return false;
        long key = ChunkPos.asLong(cx, cz);
        return ctx.containsKey(key) || PublishedChunkMirror.get(world, cx, cz) != null;
    }

    public static boolean isCenterChunk(Chunk chunk) {
        LightingState state = activeLighting();
        return state != null && chunk != null && state.centerChunk == chunk;
    }

    /** Single-ThreadLocal-lookup guard for Alfheim border writes during LIGHT. */
    public static boolean isLightingNonCenter(Chunk chunk) {
        LightingState state = activeLighting();
        return state != null && chunk != null && state.centerChunk != chunk;
    }

    /** True during active worker LIGHT when pos lies outside the center chunk. */
    public static boolean isLightingExternalPos(BlockPos pos) {
        LightingState state = activeLighting();
        if (state == null || pos == null) {
            return false;
        }
        return (pos.getX() >> 4) != state.centerChunkX || (pos.getZ() >> 4) != state.centerChunkZ;
    }

    public static final java.util.concurrent.atomic.AtomicLong DRAINED_SEEDS_PROPAGATED =
            new java.util.concurrent.atomic.AtomicLong();
    public static final java.util.concurrent.atomic.AtomicLong DRAINED_NODES_VISITED =
            new java.util.concurrent.atomic.AtomicLong();

    private static final int WORKER_BFS_CAP = 1 << 13; // 8192 nodes per chunk
    private static final int WORKER_BFS_MASK = WORKER_BFS_CAP - 1;
    private static final int[] WORKER_BFS_DIRS = {
            1, 0, 0, -1, 0, 0, 0, 1, 0, 0, -1, 0, 0, 0, 1, 0, 0, -1
    };

    private static final class WorkerBfsScratch {
        final int[] incQueue = new int[WORKER_BFS_CAP];
        final BlockPos.MutableBlockPos mut = new BlockPos.MutableBlockPos();
    }

    private static final ThreadLocal<WorkerBfsScratch> WORKER_BFS = ThreadLocal.withInitial(WorkerBfsScratch::new);

    private static void drainPendingLightDeltasToCenter(LightingState state, WorldServer world,
                                                        int centerChunkX, int centerChunkZ) {
        if (state == null || world == null || state.centerChunk == null) {
            return;
        }
        long centerKey = ChunkPos.asLong(centerChunkX, centerChunkZ);
        // Atomically drain & remove so publishChunk() doesn't re-apply stale deltas and discard preEncoded packets.
        LightDeltaBuffer buf = drainLightDeltaBuffer(world, centerKey);
        if (buf == null || buf.size == 0) {
            return;
        }
        int[] order = buf.sortedOrder();
        // Deduplicate per-voxel updates in strictly ascending canonical sourceRank order
        // (keeping the latest winning value per (sky, compactPos)).
        java.util.HashMap<Integer, Integer> dedup = new java.util.HashMap<>(Math.min(buf.size * 2, 256));
        for (int i = 0; i < order.length; i++) {
            int pv = buf.packed[order[i]];
            int key = pv & 0x10FFFF; // (sky << 20) | compact
            dedup.put(key, (pv >>> 16) & 15);
        }
        for (java.util.Map.Entry<Integer, Integer> e : dedup.entrySet()) {
            int key = e.getKey();
            boolean sky = (key & 0x100000) != 0;
            int compact = key & 0xFFFF;
            state.addDrainedSeed(sky, compact, e.getValue() & 15);
        }
    }

    /**
     * Floods all drained cross-chunk border light seeds strictly inside {@code centerChunk}
     * after {@code checkLight()} and Alfheim's worker queue drain complete, preventing clipped
     * lighting seams when a neighbor chunk ran LIGHT earlier.
     */
    public static void propagateDrainedSeedsToCenter() {
        LightingState state = activeLighting();
        if (state == null || state.world == null || state.centerChunk == null) {
            return;
        }
        if (state.drainedSkyCount == 0 && state.drainedBlockCount == 0) {
            return;
        }
        Chunk target = state.centerChunk;
        WorldServer world = state.world;
        java.util.concurrent.locks.ReentrantLock centerLock = chunkLock(target);
        if (centerLock != null) centerLock.lock();
        try {
            if (state.drainedBlockCount > 0) {
                floodDrainedSeedsIntoChunk(world, target, state.centerChunkX, state.centerChunkZ,
                        false, state.drainedBlockSeeds, state.drainedBlockVals,
                        state.drainedBlockCount, state.drainedBlockIncomingEdges);
            }
            if (state.drainedSkyCount > 0 && world.provider != null && world.provider.hasSkyLight()) {
                floodDrainedSeedsIntoChunk(world, target, state.centerChunkX, state.centerChunkZ,
                        true, state.drainedSkySeeds, state.drainedSkyVals,
                        state.drainedSkyCount, state.drainedSkyIncomingEdges);
            }
        } finally {
            state.clearDrainedSeeds();
            if (centerLock != null) centerLock.unlock();
        }
    }

    private static void floodDrainedSeedsIntoChunk(WorldServer world, Chunk target, int cx, int cz,
                                                   boolean sky, int[] seeds, int[] vals, int count,
                                                   int incomingEdges) {
        WorkerBfsScratch scratch = WORKER_BFS.get();
        int[] q = scratch.incQueue;
        BlockPos.MutableBlockPos mut = scratch.mut;
        net.minecraft.world.EnumSkyBlock type = sky
                ? net.minecraft.world.EnumSkyBlock.SKY : net.minecraft.world.EnumSkyBlock.BLOCK;
        int baseX = cx << 4;
        int baseZ = cz << 4;
        int head = 0, tail = 0;

        for (int i = 0; i < count; i++) {
            int compact = seeds[i];
            int sec = compact >>> 12;
            int ly = (compact >>> 8) & 15;
            int lz = (compact >>> 4) & 15;
            int lx = compact & 15;
            int y = (sec << 4) + ly;
            int val = vals[i] & 15;
            mut.setPos(baseX + lx, y, baseZ + lz);
            int cur = readChunkLightDirect(target, type, mut);
            if (val > cur) {
                target.setLightFor(type, mut.toImmutable(), val);
                if (val > 1 && ((tail + 1) & WORKER_BFS_MASK) != head) {
                    q[tail] = (y << 8) | (lz << 4) | lx;
                    tail = (tail + 1) & WORKER_BFS_MASK;
                }
            } else if (val == cur && val > 1) {
                // Re-flood inward in case checkLight() left stale 0 voxels adjacent to this border seed.
                if (((tail + 1) & WORKER_BFS_MASK) != head) {
                    q[tail] = (y << 8) | (lz << 4) | lx;
                    tail = (tail + 1) & WORKER_BFS_MASK;
                }
            } else if (sky && val < cur && !target.canSeeSky(mut)) {
                target.setLightFor(type, mut.toImmutable(), val);
            }
        }

        int visited = 0;
        boolean changed = false;
        while (head != tail && visited++ < WORKER_BFS_CAP) {
            int packed = q[head];
            head = (head + 1) & WORKER_BFS_MASK;
            int y = (packed >>> 8) & 255;
            int lz = (packed >>> 4) & 15;
            int lx = packed & 15;
            mut.setPos(baseX + lx, y, baseZ + lz);
            int src = readChunkLightDirect(target, type, mut);
            if (src <= 1) continue;
            for (int d = 0; d < 18; d += 3) {
                int nx = lx + WORKER_BFS_DIRS[d];
                int ny = y + WORKER_BFS_DIRS[d + 1];
                int nz = lz + WORKER_BFS_DIRS[d + 2];
                if (ny < 0 || ny >= 256) continue;
                if (nx < 0 || nx >= 16 || nz < 0 || nz >= 16) {
                    // Forward to non-incoming perpendicular/far edges so corner lamps stay seamless.
                    int outEdge = nx < 0 ? 1 : (nx >= 16 ? 2 : (nz < 0 ? 4 : 8));
                    if ((incomingEdges & outEdge) == 0 && src > 1) {
                        int nwx = baseX + nx;
                        int nwz = baseZ + nz;
                        queueExternalLightDelta(world, new BlockPos(nwx, ny, nwz), sky, src - 1);
                    }
                    continue;
                }
                mut.setPos(baseX + nx, ny, baseZ + nz);
                net.minecraft.block.state.IBlockState st = target.getBlockState(nx, ny, nz);
                int op = st.getLightOpacity(world, mut);
                if (op < 1) op = 1;
                int cand = src - op;
                if (cand <= 0) continue;
                int cur = readChunkLightDirect(target, type, mut);
                if (cand > cur) {
                    target.setLightFor(type, mut.toImmutable(), cand);
                    changed = true;
                    if (cand > 1 && ((tail + 1) & WORKER_BFS_MASK) != head) {
                        q[tail] = (ny << 8) | (nz << 4) | nx;
                        tail = (tail + 1) & WORKER_BFS_MASK;
                    }
                }
            }
        }
        if (changed) {
            target.markDirty();
        }
        DRAINED_SEEDS_PROPAGATED.addAndGet(count);
        DRAINED_NODES_VISITED.addAndGet(visited);
    }

    /** Route World.setLightFor during the worker lighting stage. */
    public static void setLightFor(World world, net.minecraft.world.EnumSkyBlock type, BlockPos pos, int value) {
        LightingState state = activeLighting();
        if (state == null) return;
        int y = pos.getY();
        if (y < 0 || y >= 256) return;
        int cx = pos.getX() >> 4;
        int cz = pos.getZ() >> 4;
        if (cx == state.centerChunkX && cz == state.centerChunkZ) {
            if (state.centerChunk != null) {
                state.centerChunk.setLightFor(type, pos, value);
            }
            return;
        }
        if (ALFHEIM_PRESENT) {
            // Under asymmetric RW AsyncRegionLock, non-center neighbors are READ-locked only:
            // route every cross-chunk write to queueExternalLightDelta so concurrent LIGHT passes
            // never mutate the same NibbleArray.
            queueExternalLightDelta(world, pos, type == net.minecraft.world.EnumSkyBlock.SKY, value);
            return;
        }
        LightCopy copy = state.copyFor(cx, cz);
        if (copy != null) {
            copy.set(type, pos, value);
        }
    }

    public static int getLightingValue(World world, net.minecraft.world.EnumSkyBlock type, BlockPos pos) {
        LightingState state = activeLighting();
        if (state == null) return type == net.minecraft.world.EnumSkyBlock.SKY ? 15 : 0;
        int y = pos.getY();
        if (y < 0) return 0;
        if (y >= 256) return type == net.minecraft.world.EnumSkyBlock.SKY ? 15 : 0;
        int cx = pos.getX() >> 4;
        int cz = pos.getZ() >> 4;
        if (cx == state.centerChunkX && cz == state.centerChunkZ) {
            return readChunkLightDirect(state.centerChunk, type, pos);
        }
        if (ALFHEIM_PRESENT) {
            ProtoChunk local = getLocalProtoChunk(world, cx, cz);
            if (local != null && local.getChunk() != null) {
                return readChunkLightDirect(local.getChunk(), type, pos);
            }
            Chunk pub = PublishedChunkMirror.get(world, cx, cz);
            if (pub != null) {
                return getChunkSafeLightFor(pub, type, pos);
            }
            if (type == net.minecraft.world.EnumSkyBlock.SKY) {
                Integer h = getHeight(world, pos);
                return (h != null && y >= h) ? 15 : 0;
            }
            return 0;
        }
        LightCopy copy = state.copyFor(cx, cz);
        if (copy != null) {
            return copy.get(type, pos);
        }
        // Outside 3x3 (rare light propagation edge): read safe fallback.
        int lx = pos.getX() & 15;
        int lz = pos.getZ() & 15;
        if (type == net.minecraft.world.EnumSkyBlock.SKY) {
            Integer h = getHeight(world, pos);
            return (h != null && y >= h) ? 15 : 0;
        }
        return 0;
    }

    private static int readChunkLightDirect(Chunk chunk, net.minecraft.world.EnumSkyBlock type, BlockPos pos) {
        if (chunk == null) return type == net.minecraft.world.EnumSkyBlock.SKY ? 15 : 0;
        int y = pos.getY();
        int lx = pos.getX() & 15;
        int lz = pos.getZ() & 15;
        net.minecraft.world.chunk.storage.ExtendedBlockStorage[] storage = chunk.getBlockStorageArray();
        int sec = y >> 4;
        if (storage != null && sec >= 0 && sec < storage.length && storage[sec] != null) {
            if (type == net.minecraft.world.EnumSkyBlock.SKY) {
                net.minecraft.world.chunk.NibbleArray arr = storage[sec].getSkyLight();
                return arr != null ? arr.get(lx, y & 15, lz) : 0;
            }
            net.minecraft.world.chunk.NibbleArray arr = storage[sec].getBlockLight();
            return arr != null ? arr.get(lx, y & 15, lz) : 0;
        }
        if (type == net.minecraft.world.EnumSkyBlock.SKY) {
            return y >= chunk.getHeightValue(lx, lz) ? 15 : 0;
        }
        return 0;
    }

    public static void enter(WorldServer world, ChunkPos pos, ProtoChunk proto, String generatorName) {
        CURRENT_CONTEXT.set(new GenerationWorkerContext(world, pos, proto, generatorName, 0L));
    }

    public static void enter(WorldServer world, ChunkPos pos, ProtoChunk proto, String generatorName, long orderSeq) {
        CURRENT_CONTEXT.set(new GenerationWorkerContext(world, pos, proto, generatorName, orderSeq));
    }

    public static void setStrictFeatureRng(boolean strict) {
        GenerationWorkerContext ctx = CURRENT_CONTEXT.get();
        if (ctx != null) {
            ctx.strictFeatureRng = strict;
        }
    }

    public static boolean isStrictFeatureRngActive() {
        GenerationWorkerContext ctx = CURRENT_CONTEXT.get();
        return ctx != null && ctx.strictFeatureRng;
    }

    /** Re-attach a captured worker context when running a serialized generator lane. */
    public static void enterContext(GenerationWorkerContext context) {
        if (context != null) {
            CURRENT_CONTEXT.set(context);
        }
    }

    public static void attachNeighbourhood(Map<Long, ProtoChunk> neighbours) {
        GenerationWorkerContext ctx = CURRENT_CONTEXT.get();
        if (ctx != null && neighbours != null) {
            ctx.putAllNeighbours(neighbours);
        }
    }

    /** Copy a 9-slot (dx+1)*3+(dz+1) stencil directly: no HashMap or Long boxing. */
    public static void attachStencil(ProtoChunk[] source) {
        GenerationWorkerContext ctx = CURRENT_CONTEXT.get();
        if (ctx == null || source == null) {
            return;
        }
        for (int i = 0; i < 9; i++) {
            ProtoChunk p = i < source.length ? source[i] : null;
            ctx.stencil[i] = p;
        }
        if (ctx.stencil[4] == null && ctx.centerProto != null) {
            ctx.stencil[4] = ctx.centerProto;
        }
    }

    public static void exit() {
        CURRENT_CONTEXT.remove();
    }

    public static boolean isGenerating() {
        return CURRENT_CONTEXT.get() != null;
    }

    private static java.util.concurrent.locks.ReentrantLock chunkLock(Chunk chunk) {
        if (chunk instanceof com.cleanroommc.worldflow.pipeline.IWorldFlowChunk) {
            return ((com.cleanroommc.worldflow.pipeline.IWorldFlowChunk) chunk).worldflow$chunkLock();
        }
        return null;
    }

    @Nullable
    public static GenerationWorkerContext getContext() {
        return CURRENT_CONTEXT.get();
    }

    /**
     * Records a block staged into {@link CascadeBlockBuffer} in the current worker's
     * read-your-own-writes overlay so subsequent reads see the staged state even on
     * already-published {@code 3x3} stencil {@link ProtoChunk}s.
     */
    public static void recordStagedOverlay(BlockPos pos, IBlockState state) {
        if (pos == null || state == null) {
            return;
        }
        GenerationWorkerContext ctx = CURRENT_CONTEXT.get();
        if (ctx != null) {
            ctx.putStagedOverlay(pos.getX(), pos.getY(), pos.getZ(), state);
        }
    }

    /** Returns {@code true} if the current worker has previously staged a write at {@code pos}. */
    public static boolean hasStagedOverlayFor(BlockPos pos) {
        if (pos == null) {
            return false;
        }
        GenerationWorkerContext ctx = CURRENT_CONTEXT.get();
        return ctx != null && ctx.hasStagedOverlayAt(pos.getX(), pos.getY(), pos.getZ());
    }

    public static boolean hasStagedOverlayForChunk(int chunkX, int chunkZ) {
        GenerationWorkerContext ctx = CURRENT_CONTEXT.get();
        return ctx != null && ctx.hasStagedOverlayForChunk(ChunkPos.asLong(chunkX, chunkZ));
    }

    /** Current worker center chunk coordinates, or null if not on a worker. */
    @Nullable
    public static int[] currentCenterChunk() {
        GenerationWorkerContext ctx = CURRENT_CONTEXT.get();
        if (ctx == null) {
            return null;
        }
        return new int[]{ctx.centerPos.x, ctx.centerPos.z};
    }

    /** Non-mutating forensic snapshot of a position across proto/anyProto/overlay/live mirror. */
    public static String probePosForDt(World world, @Nullable BlockPos pos) {
        if (pos == null) {
            return "pos=null";
        }
        int x = pos.getX(), y = pos.getY(), z = pos.getZ();
        int cx = x >> 4, cz = z >> 4;
        long key = ChunkPos.asLong(cx, cz);
        GenerationWorkerContext ctx = CURRENT_CONTEXT.get();
        StringBuilder sb = new StringBuilder(160);
        sb.append("ch=[").append(cx).append(',').append(cz).append(']');
        if (ctx != null) {
            sb.append(" ctr=[").append(ctx.centerPos.x).append(',').append(ctx.centerPos.z).append(']');
            IBlockState ov = ctx.getStagedOverlay(x, y, z);
            sb.append(" ov=").append(ov != null ? com.cleanroommc.worldflow.debug.DtForensics.fmtState(ov) : "none");
            ProtoChunk p = ctx.lookup(key);
            if (p != null) {
                sb.append(" p=").append(p.getStatus()).append(" pPub=").append(p.isPublished())
                  .append(" pSt=").append(com.cleanroommc.worldflow.debug.DtForensics.fmtState(p.getBlockStateFast(x, y, z)));
            } else {
                sb.append(" p=null");
            }
        } else {
            sb.append(" ctx=null");
        }
        if (world != null) {
            ProtoChunk any = GenerationScheduler.getInstance().getProtoChunkAny(world, key);
            if (any != null) {
                sb.append(" any=").append(any.getStatus()).append(" anyPub=").append(any.isPublished());
            } else {
                sb.append(" any=null");
            }
            Chunk mirror = PublishedChunkMirror.get(world, cx, cz);
            if (mirror != null) {
                boolean mPub = mirror instanceof com.cleanroommc.worldflow.pipeline.IWorldFlowChunk
                        && ((com.cleanroommc.worldflow.pipeline.IWorldFlowChunk) mirror).worldflow$isPublished();
                sb.append(" mirPub=").append(mPub);
            } else {
                sb.append(" mir=null");
            }
            sb.append(" hasStg=").append(CascadeBlockBuffer.INSTANCE.hasStagedBlocks(world, cx, cz));
        }
        return sb.toString();
    }

    /** Compact context summary for rate-limited diagnostics (null if not on a worker). */
    @Nullable
    public static String currentContextDebugInfo() {
        GenerationWorkerContext ctx = CURRENT_CONTEXT.get();
        if (ctx == null) {
            return null;
        }
        int dim = (ctx.world != null && ctx.world.provider != null) ? ctx.world.provider.getDimension() : 0;
        int overlaySize = ctx.stagedOverlay != null ? ctx.stagedOverlay.size() : 0;
        return "dim=" + dim + " center=[" + ctx.centerPos.x + "," + ctx.centerPos.z + "] overlay=" + overlaySize;
    }

    /** Returns the worker's local ProtoChunk for this chunk, if present (no locking). */
    @Nullable
    public static ProtoChunk getLocalProtoChunk(World world, int chunkX, int chunkZ) {
        GenerationWorkerContext ctx = CURRENT_CONTEXT.get();
        if (ctx == null) return null;
        return ctx.lookup(ChunkPos.asLong(chunkX, chunkZ));
    }

    @Nullable
    public static IBlockState getBlockState(World world, BlockPos pos) {
        return getBlockState(world, pos.getX(), pos.getY(), pos.getZ());
    }

    @Nullable
    public static IBlockState getBlockState(World world, int x, int y, int z) {
        GenerationWorkerContext ctx = CURRENT_CONTEXT.get();
        if (ctx == null) {
            return null; // Not in generating thread context
        }
        if (y < 0 || y >= 256) {
            return Blocks.AIR.getDefaultState();
        }

        int chunkX = x >> 4;
        int chunkZ = z >> 4;
        long key = ChunkPos.asLong(chunkX, chunkZ);
        int secBit = 1 << (y >> 4);

        ProtoChunk proto = ctx.lookup(key);
        if (proto != null) {
            if ((ctx.getStagedSectionMask(key) & secBit) != 0 && proto.isPublished()) {
                IBlockState overlay = ctx.getStagedOverlayUnchecked(x, y, z);
                if (overlay != null) {
                    com.cleanroommc.worldflow.debug.DtForensics.RYOW_OVERLAY_HITS.incrementAndGet();
                    return overlay;
                }
                com.cleanroommc.worldflow.debug.DtForensics.RYOW_OVERLAY_MISSES.incrementAndGet();
            }
            return proto.getBlockStateFast(x, y, z);
        }

        ProtoChunk anyProto = GenerationScheduler.getInstance().getProtoChunkAny(world, key);
        if (anyProto != null) {
            if ((ctx.getStagedSectionMask(key) & secBit) != 0 && anyProto.isPublished()) {
                IBlockState overlay = ctx.getStagedOverlayUnchecked(x, y, z);
                if (overlay != null) {
                    com.cleanroommc.worldflow.debug.DtForensics.RYOW_OVERLAY_HITS.incrementAndGet();
                    return overlay;
                }
                com.cleanroommc.worldflow.debug.DtForensics.RYOW_OVERLAY_MISSES.incrementAndGet();
            }
            return anyProto.getBlockStateFast(x, y, z);
        }

        // Read-your-own-writes overlay for blocks this worker staged to published/unloaded chunks.
        if ((ctx.getStagedSectionMask(key) & secBit) != 0) {
            IBlockState overlay = ctx.getStagedOverlayUnchecked(x, y, z);
            if (overlay != null) {
                com.cleanroommc.worldflow.debug.DtForensics.RYOW_OVERLAY_HITS.incrementAndGet();
                return overlay;
            }
        }

        // Check if loaded in live world
        Chunk loaded = PublishedChunkMirror.get(world, chunkX, chunkZ);
        if (loaded != null) {
            java.util.concurrent.locks.ReentrantLock lock = chunkLock(loaded);
            if (lock != null) lock.lock();
            try {
                return loaded.getBlockState(x & 15, y, z & 15);
            } finally {
                if (lock != null) lock.unlock();
            }
        }

        // Unloaded chunk: Return AIR immediately without triggering provideChunk
        return Blocks.AIR.getDefaultState();
    }

    @Nullable
    public static Boolean setBlockState(World world, BlockPos pos, IBlockState state, int flags) {
        GenerationWorkerContext ctx = CURRENT_CONTEXT.get();
        if (ctx == null) {
            return null;
        }
        if (pos.getY() < 0 || pos.getY() >= 256 || state == null) {
            return false;
        }

        int chunkX = pos.getX() >> 4;
        int chunkZ = pos.getZ() >> 4;
        long key = ChunkPos.asLong(chunkX, chunkZ);

        ProtoChunk proto = ctx.lookup(key);
        if (proto != null) {
            if (proto == ctx.centerProto) {
                return proto.setBlockState(pos, state);
            }
            return proto.setCrossChunkBlockState(pos, state, null, ctx.sourceCanonicalRank, ++ctx.localWriteSeq);
        }

        // Check if loaded in live world (e.g. post-publish late write)
        Chunk loaded = PublishedChunkMirror.get(world, chunkX, chunkZ);
        if (loaded instanceof com.cleanroommc.worldflow.pipeline.IWorldFlowChunk
                && ((com.cleanroommc.worldflow.pipeline.IWorldFlowChunk) loaded).worldflow$isPublished()) {
            // Never mutate a published chunk from a worker: the server thread iterates
            // its block-state palette and tile-entity map (seen as IntIdentityHashBiMap
            // ArrayIndexOutOfBoundsException). Stage for the main-thread flush instead.
            if (state.getBlock().hasTileEntity(state)) {
                TileEntity stagedTe = state.getBlock().createTileEntity(world, state);
                if (stagedTe != null) {
                    stagedTe.setWorld(world);
                    stagedTe.setPos(pos);
                    CascadeBlockBuffer.INSTANCE.stageTileEntity(world, pos, stagedTe);
                } else {
                    CascadeBlockBuffer.INSTANCE.stageTileEntity(world, pos, null);
                }
            } else {
                CascadeBlockBuffer.INSTANCE.stageTileEntity(world, pos, null);
            }
            CascadeBlockBuffer.INSTANCE.stageBlock(world, pos, state, null, "PublishedWorldView");
            ctx.putStagedOverlay(pos.getX(), pos.getY(), pos.getZ(), state);
            return true;
        }
        if (loaded != null) {
            java.util.concurrent.locks.ReentrantLock lock = chunkLock(loaded);
            if (lock != null) lock.lock();
            try {
                IBlockState res = loaded.setBlockState(pos, state);
                if (res != null) {
                    loaded.markDirty();
                }
                if (state.getBlock().hasTileEntity(state)) {
                    TileEntity te = loaded.getTileEntity(pos, Chunk.EnumCreateEntityType.CHECK);
                    if (te == null) {
                        te = state.getBlock().createTileEntity(world, state);
                        if (te != null) {
                            te.setWorld(world);
                            te.setPos(pos);
                            loaded.addTileEntity(pos, te);
                        }
                    }
                }
                return res != null;
            } finally {
                if (lock != null) lock.unlock();
            }
        }

        // Outside neighbourhood and not loaded: STAGE in CascadeBlockBuffer to avoid cascading generation.
        // Create the tile entity now so generators that place a chest and immediately query it
        // (Roguelike loot tables) do not receive null.
        if (state.getBlock().hasTileEntity(state)) {
            TileEntity stagedTe = state.getBlock().createTileEntity(world, state);
            if (stagedTe != null) {
                stagedTe.setWorld(world);
                stagedTe.setPos(pos);
                CascadeBlockBuffer.INSTANCE.stageTileEntity(world, pos, stagedTe);
            } else {
                CascadeBlockBuffer.INSTANCE.stageTileEntity(world, pos, null);
            }
        } else {
            CascadeBlockBuffer.INSTANCE.stageTileEntity(world, pos, null);
        }
        CascadeBlockBuffer.INSTANCE.stageBlock(
                world,
                pos,
                state,
                null,
                ctx.generatorName != null ? ctx.generatorName : "ParallelGenWorker"
        );
        ctx.putStagedOverlay(pos.getX(), pos.getY(), pos.getZ(), state);
        return true;
    }

    @Nullable
    public static ProtoChunk getCenterProto(World world) {
        GenerationWorkerContext ctx = CURRENT_CONTEXT.get();
        if (ctx == null || ctx.world != world) {
            return null;
        }
        return ctx.centerProto;
    }

    @Nullable
    public static Chunk getRealChunkOrNull(World world, int chunkX, int chunkZ) {
        GenerationWorkerContext ctx = CURRENT_CONTEXT.get();
        if (ctx == null) {
            return null;
        }

        long key = ChunkPos.asLong(chunkX, chunkZ);
        ProtoChunk proto = ctx.lookup(key);
        if (proto != null && proto.getChunk() != null) {
            return proto.getChunk();
        }

        ProtoChunk anyProto = GenerationScheduler.getInstance().getProtoChunkAny(world, key);
        if (anyProto != null && anyProto.getChunk() != null) {
            return anyProto.getChunk();
        }

        Chunk loaded = PublishedChunkMirror.get(world, chunkX, chunkZ);
        if (loaded != null) {
            return loaded;
        }

        return null;
    }

    @Nullable
    public static Chunk getChunk(World world, int chunkX, int chunkZ) {
        GenerationWorkerContext ctx = CURRENT_CONTEXT.get();
        if (ctx == null) {
            return null;
        }

        long key = ChunkPos.asLong(chunkX, chunkZ);
        ProtoChunk proto = ctx.lookup(key);
        if (proto != null) {
            return proto.getChunk();
        }

        ProtoChunk anyProto = GenerationScheduler.getInstance().getProtoChunkAny(world, key);
        if (anyProto != null && anyProto.getChunk() != null) {
            return anyProto.getChunk();
        }

        Chunk loaded = PublishedChunkMirror.get(world, chunkX, chunkZ);
        if (loaded != null) {
            return loaded;
        }

        // Return empty chunk so queries don't NPE, but NEVER trigger synchronous disk load or generateChunk
        return ctx.getOrCreateEmptyChunk(chunkX, chunkZ);
    }

    @Nullable
    public static Biome getBiome(World world, BlockPos pos) {
        GenerationWorkerContext ctx = CURRENT_CONTEXT.get();
        if (ctx == null) {
            return null;
        }

        int chunkX = pos.getX() >> 4;
        int chunkZ = pos.getZ() >> 4;
        long key = ChunkPos.asLong(chunkX, chunkZ);

        BiomeProvider provider = WorkerGeneratorContext.get().getBiomeProvider(world);

        ProtoChunk proto = ctx.lookup(key);
        if (proto != null) {
            Biome b = proto.getBiome(pos, provider);
            if (b != null) return b;
        }

        ProtoChunk anyProto = GenerationScheduler.getInstance().getProtoChunkAny(world, key);
        if (anyProto != null) {
            Biome b = anyProto.getBiome(pos, provider);
            if (b != null) return b;
        }

        Chunk loaded = PublishedChunkMirror.get(world, chunkX, chunkZ);
        if (loaded != null) {
            java.util.concurrent.locks.ReentrantLock lock = chunkLock(loaded);
            if (lock != null) lock.lock();
            Biome b;
            try {
                b = loaded.getBiome(pos, provider);
            } finally {
                if (lock != null) lock.unlock();
            }
            if (b != null) return b;
        }

        if (provider != null) {
            try {
                Biome b = provider.getBiome(pos);
                if (b != null) return b;
            } catch (Throwable ignored) {
            }
        }

        return Biomes.PLAINS;
    }

    @Nullable
    public static Integer getHeight(World world, BlockPos pos) {
        GenerationWorkerContext ctx = CURRENT_CONTEXT.get();
        if (ctx == null) {
            return null;
        }

        int chunkX = pos.getX() >> 4;
        int chunkZ = pos.getZ() >> 4;
        long key = ChunkPos.asLong(chunkX, chunkZ);

        ProtoChunk proto = ctx.lookup(key);
        if (proto != null) {
            return proto.getHeight(pos);
        }

        Chunk loaded = PublishedChunkMirror.get(world, chunkX, chunkZ);
        if (loaded != null) {
            java.util.concurrent.locks.ReentrantLock lock = chunkLock(loaded);
            if (lock != null) lock.lock();
            try {
                return loaded.getHeight(pos);
            } finally {
                if (lock != null) lock.unlock();
            }
        }

        return 64;
    }

    @Nullable
    private static TileEntity createMissingTileEntity(World world, BlockPos pos, IBlockState state) {
        if (state == null || !state.getBlock().hasTileEntity(state)) {
            return null;
        }
        TileEntity te = state.getBlock().createTileEntity(world, state);
        if (te == null) {
            return null;
        }
        te.setWorld(world);
        te.setPos(pos);
        setTileEntity(world, pos, te);
        return te;
    }

    @Nullable
    public static WorldServer getCurrentWorld() {
        GenerationWorkerContext ctx = CURRENT_CONTEXT.get();
        return ctx != null ? ctx.world : null;
    }

    @Nullable
    public static TileEntity getTileEntity(World world, BlockPos pos) {
        GenerationWorkerContext ctx = CURRENT_CONTEXT.get();
        if (ctx == null) {
            return null;
        }

        int chunkX = pos.getX() >> 4;
        int chunkZ = pos.getZ() >> 4;
        long key = ChunkPos.asLong(chunkX, chunkZ);

        ProtoChunk proto = ctx.lookup(key);
        if (proto != null) {
            if (proto.isPublished()) {
                TileEntity stagedInProto = CascadeBlockBuffer.INSTANCE.getStagedTileEntity(world, pos);
                if (stagedInProto != null) {
                    return stagedInProto;
                }
                return proto.getTileEntity(pos);
            }
            TileEntity te = proto.getTileEntity(pos);
            if (te != null) {
                return te;
            }
            TileEntity stagedInProto = CascadeBlockBuffer.INSTANCE.getStagedTileEntity(world, pos);
            if (stagedInProto != null) {
                return stagedInProto;
            }
            return createMissingTileEntity(world, pos, proto.getBlockState(pos));
        }

        Chunk loaded = PublishedChunkMirror.get(world, chunkX, chunkZ);
        if (loaded != null) {
            TileEntity stagedInLoaded = CascadeBlockBuffer.INSTANCE.getStagedTileEntity(world, pos);
            if (stagedInLoaded != null) {
                return stagedInLoaded;
            }
            java.util.concurrent.locks.ReentrantLock lock = chunkLock(loaded);
            if (lock != null) lock.lock();
            try {
                TileEntity te = loaded.getTileEntity(pos, Chunk.EnumCreateEntityType.CHECK);
                if (te != null) {
                    return te;
                }
                return createMissingTileEntity(world, pos, loaded.getBlockState(pos));
            } finally {
                if (lock != null) lock.unlock();
            }
        }

        // Staged cross-chunk block: return the live TE instance so generators can
        // configure it before the block is flushed into the real chunk.
        TileEntity staged = CascadeBlockBuffer.INSTANCE.getStagedTileEntity(world, pos);
        if (staged != null) {
            return staged;
        }
        return createMissingTileEntity(world, pos, CascadeBlockBuffer.INSTANCE.getStagedBlockState(world, pos));
    }

    public static boolean setTileEntity(World world, BlockPos pos, TileEntity tileEntity) {
        GenerationWorkerContext ctx = CURRENT_CONTEXT.get();
        if (ctx == null || tileEntity == null) {
            return false;
        }

        int chunkX = pos.getX() >> 4;
        int chunkZ = pos.getZ() >> 4;
        long key = ChunkPos.asLong(chunkX, chunkZ);

        // ATOMICITY GUARD: Verify the block at this position actually supports a TileEntity!
        IBlockState currentBlock = getBlockState(world, pos);
        if (currentBlock == null || !currentBlock.getBlock().hasTileEntity(currentBlock)) {
            com.cleanroommc.worldflow.WorldFlow.LOGGER.warn("[WorldFlow] TileEntity Atomicity Guard: Rejected TileEntity {} at {} because block is {}",
                    tileEntity.getClass().getName(), pos,
                    currentBlock != null ? currentBlock.getBlock().getRegistryName() : "null");
            com.cleanroommc.worldflow.pipeline.GenerationScheduler.getInstance().guardsBlockedCount.incrementAndGet();
            return false;
        }

        tileEntity.setWorld(world);
        tileEntity.setPos(pos);

        ProtoChunk proto = ctx.lookup(key);
        if (proto != null) {
            proto.addTileEntity(pos, tileEntity);
            return true;
        }

        Chunk loaded = PublishedChunkMirror.get(world, chunkX, chunkZ);
        if (loaded instanceof com.cleanroommc.worldflow.pipeline.IWorldFlowChunk
                && ((com.cleanroommc.worldflow.pipeline.IWorldFlowChunk) loaded).worldflow$isPublished()) {
            CascadeBlockBuffer.INSTANCE.stageTileEntity(world, pos, tileEntity);
            return true;
        }
        if (loaded != null) {
            java.util.concurrent.locks.ReentrantLock lock = chunkLock(loaded);
            if (lock != null) lock.lock();
            try {
                IBlockState loadedState = loaded.getBlockState(pos);
                if (loadedState == null || !loadedState.getBlock().hasTileEntity(loadedState)) {
                    com.cleanroommc.worldflow.pipeline.GenerationScheduler.getInstance().guardsBlockedCount.incrementAndGet();
                    return false;
                }
                loaded.addTileEntity(pos, tileEntity);
                loaded.markDirty();
            } finally {
                if (lock != null) lock.unlock();
            }
            if (world instanceof WorldServer) {
                ((WorldServer) world).addScheduledTask(() -> {
                    if (PublishedChunkMirror.get(world, chunkX, chunkZ) != null) {
                        world.addTileEntity(tileEntity);
                    }
                });
            }
            return true;
        }

        net.minecraft.nbt.NBTTagCompound nbt = new net.minecraft.nbt.NBTTagCompound();
        try {
            tileEntity.writeToNBT(nbt);
        } catch (Throwable t) {
            com.cleanroommc.worldflow.WorldFlow.LOGGER.debug("[WorldFlow] Failed to serialize staged TileEntity NBT", t);
        }
        CascadeBlockBuffer.INSTANCE.stageTileEntity(world, pos, tileEntity);
        CascadeBlockBuffer.INSTANCE.stageBlock(
                world,
                pos,
                currentBlock,
                nbt,
                ctx.generatorName != null ? ctx.generatorName : "ParallelGenWorker"
        );
        return true;
    }

    @Nullable
    public static Boolean isBlockLoaded(World world, BlockPos pos) {
        GenerationWorkerContext ctx = CURRENT_CONTEXT.get();
        if (ctx == null) {
            return null;
        }
        int chunkX = pos.getX() >> 4;
        int chunkZ = pos.getZ() >> 4;
        long key = ChunkPos.asLong(chunkX, chunkZ);
        if (ctx.containsKey(key)) {
            return true;
        }
        return PublishedChunkMirror.get(world, chunkX, chunkZ) != null;
    }

    public static int getLight(World world, BlockPos pos, boolean checkNeighbors) {
        // Exact vanilla World.getLight(pos, checkNeighbors) neighbor-brightness parity.
        if (checkNeighbors) {
            IBlockState state = getBlockState(world, pos);
            if (state != null && state.useNeighborBrightness()) {
                int i1 = getLight(world, pos.up(), false);
                int i = getLight(world, pos.east(), false);
                int j = getLight(world, pos.west(), false);
                int k = getLight(world, pos.south(), false);
                int l = getLight(world, pos.north(), false);
                if (i > i1) i1 = i;
                if (j > i1) i1 = j;
                if (k > i1) i1 = k;
                if (l > i1) i1 = l;
                return i1;
            }
        }
        if (pos.getY() < 0) return 0;
        BlockPos clamped = pos.getY() >= 256 ? new BlockPos(pos.getX(), 255, pos.getZ()) : pos;
        return getLightAt(world, clamped);
    }

    private static int getLightAt(World world, BlockPos pos) {
        if (activeLighting() != null) {
            int sky = getLightingValue(world, net.minecraft.world.EnumSkyBlock.SKY, pos);
            int block = getLightingValue(world, net.minecraft.world.EnumSkyBlock.BLOCK, pos);
            return Math.max(block, sky);
        }
        GenerationWorkerContext ctx = CURRENT_CONTEXT.get();
        if (ctx == null) {
            return 15;
        }
        if (pos.getY() < 0) return 0;
        if (pos.getY() >= 256) return 15;

        int chunkX = pos.getX() >> 4;
        int chunkZ = pos.getZ() >> 4;
        long key = ChunkPos.asLong(chunkX, chunkZ);

        ProtoChunk proto = ctx.lookup(key);
        if (proto != null) {
            return getChunkSafeLight(proto.getChunk(), pos);
        }

        Chunk loaded = PublishedChunkMirror.get(world, chunkX, chunkZ);
        if (loaded != null) {
            return getChunkSafeLight(loaded, pos);
        }

        Integer height = getHeight(world, pos);
        return (height != null && pos.getY() >= height) ? 15 : 0;
    }

    /** Exact vanilla World.getLightFromNeighborsFor(EnumSkyBlock, BlockPos) parity. */
    public static int getLightFromNeighborsFor(World world, net.minecraft.world.EnumSkyBlock type, BlockPos pos) {
        if (world != null && world.provider != null && !world.provider.hasSkyLight()
                && type == net.minecraft.world.EnumSkyBlock.SKY) {
            return 0;
        }
        if (pos.getY() < 0) {
            pos = new BlockPos(pos.getX(), 0, pos.getZ());
        }
        if (pos.getY() >= 256) {
            return type == net.minecraft.world.EnumSkyBlock.SKY ? 15 : 0;
        }
        IBlockState state = getBlockState(world, pos);
        if (state != null && state.useNeighborBrightness()) {
            int i1 = getLightFor(world, type, pos.up());
            int i = getLightFor(world, type, pos.east());
            int j = getLightFor(world, type, pos.west());
            int k = getLightFor(world, type, pos.south());
            int l = getLightFor(world, type, pos.north());
            if (i > i1) i1 = i;
            if (j > i1) i1 = j;
            if (k > i1) i1 = k;
            if (l > i1) i1 = l;
            return i1;
        }
        return getLightFor(world, type, pos);
    }

    public static int getLightFor(World world, net.minecraft.world.EnumSkyBlock type, BlockPos pos) {
        // Vanilla World.getLightFor clamps y<0 to y=0 instead of returning 0.
        if (pos.getY() < 0) pos = new BlockPos(pos.getX(), 0, pos.getZ());
        if (pos.getY() >= 256) return type == net.minecraft.world.EnumSkyBlock.SKY ? 15 : 0;
        if (activeLighting() != null) {
            return getLightingValue(world, type, pos);
        }

        GenerationWorkerContext ctx = CURRENT_CONTEXT.get();
        if (ctx == null) {
            return type == net.minecraft.world.EnumSkyBlock.SKY ? 15 : 0;
        }

        int chunkX = pos.getX() >> 4;
        int chunkZ = pos.getZ() >> 4;
        long key = ChunkPos.asLong(chunkX, chunkZ);

        ProtoChunk proto = ctx.lookup(key);
        if (proto != null) {
            return getChunkSafeLightFor(proto.getChunk(), type, pos);
        }

        Chunk loaded = PublishedChunkMirror.get(world, chunkX, chunkZ);
        if (loaded != null) {
            return getChunkSafeLightFor(loaded, type, pos);
        }

        Integer height = getHeight(world, pos);
        if (type == net.minecraft.world.EnumSkyBlock.SKY) {
            return (height != null && pos.getY() >= height) ? 15 : 0;
        }
        return 0;
    }

    public static int getCombinedLight(World world, BlockPos pos, int lightValue) {
        int sky = getLightFromNeighborsFor(world, net.minecraft.world.EnumSkyBlock.SKY, pos);
        int block = getLightFromNeighborsFor(world, net.minecraft.world.EnumSkyBlock.BLOCK, pos);
        if (block < lightValue) {
            block = lightValue;
        }
        return sky << 20 | block << 4;
    }

    public static int getChunkSafeLight(Chunk chunk, BlockPos pos) {
        if (chunk == null) return pos.getY() >= 64 ? 15 : 0;
        java.util.concurrent.locks.ReentrantLock lock = chunkLock(chunk);
        if (lock != null) lock.lock();
        try {
            return getChunkSafeLightRaw(chunk, pos);
        } finally {
            if (lock != null) lock.unlock();
        }
    }

    private static int getChunkSafeLightRaw(Chunk chunk, BlockPos pos) {
        int y = pos.getY();
        if (y < 0) return 0;
        if (y >= 256) return 15;
        net.minecraft.world.chunk.storage.ExtendedBlockStorage[] storage = chunk.getBlockStorageArray();
        int sec = y >> 4;
        int lx = pos.getX() & 15;
        int ly = y & 15;
        int lz = pos.getZ() & 15;
        if (storage != null && sec >= 0 && sec < storage.length && storage[sec] != null) {
            net.minecraft.world.chunk.storage.ExtendedBlockStorage ebs = storage[sec];
            int blockLight = ebs.getBlockLight(lx, ly, lz);
            net.minecraft.world.chunk.NibbleArray skyArr = ebs.getSkyLight();
            int skyLight = 0;
            if (skyArr != null) {
                skyLight = skyArr.get(lx, ly, lz);
                if (skyLight == 0 && chunk.getHeightValue(lx, lz) <= y) {
                    skyLight = 15;
                }
            }
            return Math.max(blockLight, skyLight);
        }
        boolean hasSky = chunk.getWorld() == null || chunk.getWorld().provider == null || chunk.getWorld().provider.hasSkyLight();
        if (!hasSky) return 0;
        int topY = chunk.getHeightValue(lx, lz);
        return y >= topY ? 15 : 0;
    }

    public static int getChunkSafeLightFor(Chunk chunk, net.minecraft.world.EnumSkyBlock type, BlockPos pos) {
        if (activeLighting() != null) return getLightingValue(chunk != null ? chunk.getWorld() : null, type, pos);
        if (chunk == null) return type == net.minecraft.world.EnumSkyBlock.SKY ? (pos.getY() >= 64 ? 15 : 0) : 0;
        java.util.concurrent.locks.ReentrantLock lock = chunkLock(chunk);
        if (lock != null) lock.lock();
        try {
            return getChunkSafeLightForRaw(chunk, type, pos);
        } finally {
            if (lock != null) lock.unlock();
        }
    }

    private static int getChunkSafeLightForRaw(Chunk chunk, net.minecraft.world.EnumSkyBlock type, BlockPos pos) {
        int y = pos.getY();
        if (y < 0) return 0;
        if (y >= 256) return type == net.minecraft.world.EnumSkyBlock.SKY ? 15 : 0;
        net.minecraft.world.chunk.storage.ExtendedBlockStorage[] storage = chunk.getBlockStorageArray();
        int sec = y >> 4;
        int lx = pos.getX() & 15;
        int ly = y & 15;
        int lz = pos.getZ() & 15;
        if (storage != null && sec >= 0 && sec < storage.length && storage[sec] != null) {
            net.minecraft.world.chunk.storage.ExtendedBlockStorage ebs = storage[sec];
            if (type == net.minecraft.world.EnumSkyBlock.SKY) {
                net.minecraft.world.chunk.NibbleArray skyArr = ebs.getSkyLight();
                if (skyArr == null) {
                    return 0;
                }
                int sky = skyArr.get(lx, ly, lz);
                if (sky == 0 && chunk.getHeightValue(lx, lz) <= y) {
                    sky = 15;
                }
                return sky;
            } else {
                return ebs.getBlockLight(lx, ly, lz);
            }
        }
        if (type == net.minecraft.world.EnumSkyBlock.SKY) {
            boolean hasSky = chunk.getWorld() == null || chunk.getWorld().provider == null || chunk.getWorld().provider.hasSkyLight();
            if (!hasSky) return 0;
            int topY = chunk.getHeightValue(lx, lz);
            return y >= topY ? 15 : 0;
        }
        return 0;
    }
}
