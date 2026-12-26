package com.cleanroommc.worldflow.pipeline.lighting;

import net.minecraft.block.state.IBlockState;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.EnumSkyBlock;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.NibbleArray;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Starlight-inspired allocation-free flat {@code int[]}-queue light propagator for
 * outer-edge cross-chunk light deltas on the main server thread.
 *
 * <ul>
 *   <li>Zero {@link BlockPos} / {@link Long} boxing during BFS propagation (single reused
 *       {@link BlockPos.MutableBlockPos} for opacity queries).</li>
 *   <li>Caches the loaded {@code 3x3} {@link Chunk} and {@link ExtendedBlockStorage} arrays
 *       plus an {@code int[9]} non-empty section bitmap for O(1) section fast-skip.</li>
 *   <li>Batches {@code world.notifyLightSet} once per dirty {@code 16x16x16} section rather
 *       than once per voxel.</li>
 *   <li>Runs darkening then brightening BFS with exact Minecraft opacity semantics.</li>
 * </ul>
 */
public final class FlatLightPropagator {

    private static final int QUEUE_CAP = 1 << 14; // 16384 packed entries
    private static final int QUEUE_MASK = QUEUE_CAP - 1;
    private static final int[] DIRS = {
            1, 0, 0,
            -1, 0, 0,
            0, 1, 0,
            0, -1, 0,
            0, 0, 1,
            0, 0, -1
    };

    private static final class Scratch {
        final int[] incQueue = new int[QUEUE_CAP];
        final int[] decQueue = new int[QUEUE_CAP];
        final int[] decLevel = new int[QUEUE_CAP];
        final Chunk[] chunks = new Chunk[9];
        final ExtendedBlockStorage[][] sections = new ExtendedBlockStorage[9][];
        final int[] dirtyMask = new int[9];
        final int[] nonEmptyMask = new int[9];
        final BlockPos.MutableBlockPos mut = new BlockPos.MutableBlockPos();
    }

    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    public static final AtomicLong PROPAGATED_CHUNKS = new AtomicLong();
    public static final AtomicLong PROPAGATED_NODES = new AtomicLong();
    public static final AtomicLong SECTION_NOTIFIES = new AtomicLong();
    public static final AtomicLong BUDGET_EXHAUSTED = new AtomicLong();

    private FlatLightPropagator() {
    }

    /** Packs (relX in 0..47, y in 0..255, relZ in 0..47) into 20 bits. */
    private static int pack(int rx, int y, int rz) {
        return (y << 12) | (rx << 6) | rz;
    }

    private static int getLight(Scratch s, int rx, int y, int rz, boolean sky) {
        if (y < 0) return 0;
        if (y >= 256) return sky ? 15 : 0;
        int sx = rx >> 4;
        int sz = rz >> 4;
        int slot = sx * 3 + sz;
        int sy = y >> 4;
        if ((s.nonEmptyMask[slot] & (1 << sy)) == 0) {
            Chunk c = s.chunks[slot];
            if (c == null) return 0;
            return sky && c.canSeeSky(s.mut.setPos((c.x << 4) + (rx & 15), y, (c.z << 4) + (rz & 15))) ? 15 : 0;
        }
        ExtendedBlockStorage st = s.sections[slot][sy];
        if (st == null) return sky ? 15 : 0;
        NibbleArray arr = sky ? st.getSkyLight() : st.getBlockLight();
        return arr != null ? arr.get(rx & 15, y & 15, rz & 15) : (sky ? 15 : 0);
    }

    private static void setLight(Scratch s, int rx, int y, int rz, boolean sky, int val) {
        int sx = rx >> 4;
        int sz = rz >> 4;
        int slot = sx * 3 + sz;
        Chunk c = s.chunks[slot];
        if (c == null || y < 0 || y >= 256) return;
        int sy = y >> 4;
        ExtendedBlockStorage[] arr = s.sections[slot];
        if (arr == null) return;
        ExtendedBlockStorage st = arr[sy];
        if (st == null || st == Chunk.NULL_BLOCK_STORAGE) {
            return; // Never allocate new empty sections from border delta propagation
        }
        NibbleArray nib = sky ? st.getSkyLight() : st.getBlockLight();
        if (nib == null) {
            if (val == 0 && !sky) return;
            nib = new NibbleArray();
            if (sky) {
                st.setSkyLight(nib);
            } else {
                st.setBlockLight(nib);
            }
        }
        int lx = rx & 15;
        int ly = y & 15;
        int lz = rz & 15;
        if (nib.get(lx, ly, lz) != val) {
            nib.set(lx, ly, lz, val);
            s.dirtyMask[slot] |= (1 << sy);
        }
    }

    private static int getOpacity(WorldServer world, Scratch s, int rx, int y, int rz) {
        if (y < 0 || y >= 256) return 1;
        int sx = rx >> 4;
        int sz = rz >> 4;
        int slot = sx * 3 + sz;
        int sy = y >> 4;
        if ((s.nonEmptyMask[slot] & (1 << sy)) == 0) {
            return 1;
        }
        ExtendedBlockStorage st = s.sections[slot][sy];
        if (st == null) return 1;
        Chunk c = s.chunks[slot];
        IBlockState state = st.get(rx & 15, y & 15, rz & 15);
        int op = state.getLightOpacity(world, s.mut.setPos((c.x << 4) + (rx & 15), y, (c.z << 4) + (rz & 15)));
        return op > 1 ? op : 1;
    }

    /**
     * Propagates deduplicated border light seeds for chunk {@code (centerX, centerZ)} across
     * the loaded {@code 3x3} window.
     *
     * @param packedSeeds compact local positions {@code (sec<<12)|(ly<<8)|(lz<<4)|lx}
     * @param seedValues  target light levels {@code 0..15}
     * @param count       number of valid seeds
     * @param sky         true for SKY, false for BLOCK
     * @return true if propagated cleanly; false if neighbors weren't loaded (caller may fall back)
     */
    public static boolean propagate(WorldServer world, int centerX, int centerZ,
                                    int[] packedSeeds, int[] seedValues, int count, boolean sky) {
        return propagate(world, centerX, centerZ, packedSeeds, seedValues, count, sky, null);
    }

    /**
     * Propagates deduplicated border light seeds for chunk {@code (centerX, centerZ)} across
     * the loaded {@code 3x3} window.
     *
     * @param packedSeeds   compact local positions {@code (sec<<12)|(ly<<8)|(lz<<4)|lx}
     * @param seedValues    target light levels {@code 0..15}
     * @param count         number of valid seeds
     * @param sky           true for SKY, false for BLOCK
     * @param outDirtyMasks optional 9-element array filled with modified 16x16x16 section masks
     *                      per slot {@code (dx+1)*3+(dz+1)} for client resync packets
     * @return true if propagated cleanly; false if neighbors weren't loaded (caller may fall back)
     */
    public static boolean propagate(WorldServer world, int centerX, int centerZ,
                                    int[] packedSeeds, int[] seedValues, int count, boolean sky,
                                    int[] outDirtyMasks) {
        if (outDirtyMasks != null) {
            for (int i = 0; i < 9 && i < outDirtyMasks.length; i++) {
                outDirtyMasks[i] = 0;
            }
        }
        if (world == null || count <= 0) {
            return true;
        }
        Scratch s = SCRATCH.get();
        int loadedCount = 0;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                int slot = (dx + 1) * 3 + (dz + 1);
                s.dirtyMask[slot] = 0;
                Chunk c = world.getChunkProvider().getLoadedChunk(centerX + dx, centerZ + dz);
                s.chunks[slot] = c;
                if (c != null) {
                    loadedCount++;
                    ExtendedBlockStorage[] arr = c.getBlockStorageArray();
                    s.sections[slot] = arr;
                    int mask = 0;
                    if (arr != null) {
                        for (int sy = 0; sy < arr.length && sy < 16; sy++) {
                            if (arr[sy] != null && arr[sy] != Chunk.NULL_BLOCK_STORAGE) {
                                mask |= (1 << sy);
                            }
                        }
                    }
                    s.nonEmptyMask[slot] = mask;
                } else {
                    s.sections[slot] = null;
                    s.nonEmptyMask[slot] = 0;
                }
            }
        }
        if (loadedCount == 0 || s.chunks[4] == null) {
            return false;
        }

        int incHead = 0, incTail = 0;
        int decHead = 0, decTail = 0;

        for (int i = 0; i < count; i++) {
            int compact = packedSeeds[i];
            int y = ((compact >>> 12) << 4) | ((compact >>> 8) & 15);
            int rx = 16 + (compact & 15);
            int rz = 16 + ((compact >>> 4) & 15);
            int target = seedValues[i] & 15;
            int current = getLight(s, rx, y, rz, sky);
            if (target > current) {
                setLight(s, rx, y, rz, sky, target);
                if (((incTail + 1) & QUEUE_MASK) != incHead) {
                    s.incQueue[incTail] = pack(rx, y, rz);
                    incTail = (incTail + 1) & QUEUE_MASK;
                }
            } else if (target < current) {
                if (((decTail + 1) & QUEUE_MASK) != decHead) {
                    s.decQueue[decTail] = pack(rx, y, rz);
                    s.decLevel[decTail] = current;
                    decTail = (decTail + 1) & QUEUE_MASK;
                }
                setLight(s, rx, y, rz, sky, target);
            } else if (target > 0) {
                // Re-flood outward in case a neighbor had a lower stale value across the seam.
                if (((incTail + 1) & QUEUE_MASK) != incHead) {
                    s.incQueue[incTail] = pack(rx, y, rz);
                    incTail = (incTail + 1) & QUEUE_MASK;
                }
            }
        }

        int visited = 0;
        final int nodeBudget = 16384;

        // 1. Darkening BFS: clear descending old-light chains, re-seeding brighter neighbors.
        while (decHead != decTail && visited++ < nodeBudget) {
            int p = s.decQueue[decHead];
            int oldLevel = s.decLevel[decHead];
            decHead = (decHead + 1) & QUEUE_MASK;
            int y = (p >>> 12) & 255;
            int rx = (p >>> 6) & 63;
            int rz = p & 63;
            for (int d = 0; d < 18; d += 3) {
                int nx = rx + DIRS[d];
                int ny = y + DIRS[d + 1];
                int nz = rz + DIRS[d + 2];
                if (nx < 0 || nx >= 48 || nz < 0 || nz >= 48 || ny < 0 || ny >= 256) continue;
                int nSlot = (nx >> 4) * 3 + (nz >> 4);
                if (s.chunks[nSlot] == null) continue;
                int nl = getLight(s, nx, ny, nz, sky);
                if (nl == 0) continue;
                if (nl < oldLevel) {
                    setLight(s, nx, ny, nz, sky, 0);
                    if (((decTail + 1) & QUEUE_MASK) != decHead) {
                        s.decQueue[decTail] = pack(nx, ny, nz);
                        s.decLevel[decTail] = nl;
                        decTail = (decTail + 1) & QUEUE_MASK;
                    }
                } else {
                    if (((incTail + 1) & QUEUE_MASK) != incHead) {
                        s.incQueue[incTail] = pack(nx, ny, nz);
                        incTail = (incTail + 1) & QUEUE_MASK;
                    }
                }
            }
        }

        // 2. Brightening BFS: flood light outward using exact opacity semantics.
        while (incHead != incTail && visited++ < nodeBudget) {
            int p = s.incQueue[incHead];
            incHead = (incHead + 1) & QUEUE_MASK;
            int y = (p >>> 12) & 255;
            int rx = (p >>> 6) & 63;
            int rz = p & 63;
            int src = getLight(s, rx, y, rz, sky);
            if (src <= 1) continue;
            for (int d = 0; d < 18; d += 3) {
                int nx = rx + DIRS[d];
                int ny = y + DIRS[d + 1];
                int nz = rz + DIRS[d + 2];
                if (nx < 0 || nx >= 48 || nz < 0 || nz >= 48 || ny < 0 || ny >= 256) continue;
                int nSlot = (nx >> 4) * 3 + (nz >> 4);
                if (s.chunks[nSlot] == null) continue;
                int op = getOpacity(world, s, nx, ny, nz);
                int candidate = src - op;
                if (candidate <= 0) continue;
                int cur = getLight(s, nx, ny, nz, sky);
                if (candidate > cur) {
                    setLight(s, nx, ny, nz, sky, candidate);
                    if (candidate > 1 && ((incTail + 1) & QUEUE_MASK) != incHead) {
                        s.incQueue[incTail] = pack(nx, ny, nz);
                        incTail = (incTail + 1) & QUEUE_MASK;
                    }
                }
            }
        }

        if (visited >= nodeBudget) {
            BUDGET_EXHAUSTED.incrementAndGet();
        }

        // 3. Batch one notifyLightSet per dirty 16x16x16 section, record client resend masks,
        //    and mark dirty once per chunk.
        for (int slot = 0; slot < 9; slot++) {
            int mask = s.dirtyMask[slot];
            if (outDirtyMasks != null && slot < outDirtyMasks.length) {
                outDirtyMasks[slot] = mask;
            }
            Chunk c = s.chunks[slot];
            s.chunks[slot] = null;
            s.sections[slot] = null;
            if (mask == 0 || c == null) continue;
            c.markDirty();
            int baseX = (c.x << 4) + 8;
            int baseZ = (c.z << 4) + 8;
            for (int sy = 0; sy < 16; sy++) {
                if ((mask & (1 << sy)) != 0) {
                    try {
                        world.notifyLightSet(s.mut.setPos(baseX, (sy << 4) + 8, baseZ));
                        SECTION_NOTIFIES.incrementAndGet();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }

        PROPAGATED_CHUNKS.incrementAndGet();
        PROPAGATED_NODES.addAndGet(visited);
        return true;
    }
}
