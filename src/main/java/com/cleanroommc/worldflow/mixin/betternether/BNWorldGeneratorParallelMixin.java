package com.cleanroommc.worldflow.mixin.betternether;

import com.cleanroommc.worldflow.pipeline.compat.BetterNetherMetrics;
import com.cleanroommc.worldflow.pipeline.compat.BetterNetherScratch;
import com.cleanroommc.worldflow.pipeline.compat.BetterNetherStencil;
import net.minecraft.block.Block;
import net.minecraft.block.BlockGravel;
import net.minecraft.block.BlockNetherBrick;
import net.minecraft.block.BlockNetherrack;
import net.minecraft.block.BlockSoulSand;
import net.minecraft.block.material.Material;
import net.minecraft.block.state.IBlockState;
import net.minecraft.init.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import paulevs.betternether.biomes.BiomeRegister;
import paulevs.betternether.biomes.NetherBiome;
import paulevs.betternether.blocks.BlocksRegister;
import paulevs.betternether.structures.IStructureWorld;
import paulevs.betternether.structures.city.CityStructureManager;
import paulevs.betternether.structures.plants.StructureWartCap;
import paulevs.betternether.world.BNWorldGenerator;

import java.util.ArrayList;
import java.util.Random;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Eliminates the global {@code worldflow$bnLock} bottleneck on Nether generation and removes
 * per-block {@code BlockPos} / {@code World.getBlockState} churn and duplicate 3D Worley lookups.
 *
 * <p>CFR audit confirmed {@code WorleyNoiseIDDistorted3D}, {@code Dither}, and
 * {@code PermutationTable} are 100% immutable. Only {@code BIO_ARRAY}, {@code popPos},
 * {@code pos}, and {@code coordinateRandom} are mutable static scratch fields. This mixin
 * isolates all scratch state per thread via {@link BetterNetherScratch}, caches biome ID queries
 * within each chunk via an O(1) stamp-cleared direct-mapped table, and reads block states
 * through a RYOW-safe 2x2 {@link BetterNetherStencil}.</p>
 */
@Mixin(value = BNWorldGenerator.class, remap = false)
public abstract class BNWorldGeneratorParallelMixin {

    @Shadow public static IStructureWorld[] globalStructuresLand;
    @Shadow public static IStructureWorld[] globalStructuresLava;
    @Shadow public static IStructureWorld[] globalStructuresCave;
    @Shadow public static StructureWartCap wartCapGen;
    @Shadow public static boolean hasCleaningPass;
    @Shadow private static float plantDensity;
    @Shadow private static float structueDensity;
    @Shadow private static IBlockState state_air;
    @Shadow private static CityStructureManager cityManager;

    @Shadow private static int getBiome(int x, int y, int z) { throw new AssertionError(); }
    @Shadow private static BlockPos downRay(World world, BlockPos start) { throw new AssertionError(); }
    @Shadow private static void spawnOre(IBlockState state, World world, BlockPos pos, Random random) { throw new AssertionError(); }

    @Unique
    private static final ReentrantLock worldflow$bnStructLock = new ReentrantLock();
    @Unique
    private static final ReentrantLock worldflow$bnCityLock = new ReentrantLock();

    @Unique
    private static final ThreadLocal<BetterNetherScratch> worldflow$bnScratch =
            ThreadLocal.withInitial(BetterNetherScratch::new);

    @Unique
    private static int worldflow$cachedBiomeId(BetterNetherScratch scratch, int wx, int wy, int wz,
                                               int sx, int sz, int stamp) {
        int dx = wx - sx + 128;
        int dz = wz - sz + 128;
        if ((dx | dz | wy) < 0 || dx > 255 || dz > 255 || wy > 255) {
            return getBiome(wx, wy, wz);
        }
        int key = (dx << 16) | (wy << 8) | dz;
        int slot = (key * 0x9E3779B1) >>> (32 - BetterNetherScratch.CACHE_BITS);
        if (scratch.idStamps[slot] == stamp && scratch.idKeys[slot] == key) {
            return scratch.idVals[slot];
        }
        int val = getBiome(wx, wy, wz);
        scratch.idStamps[slot] = stamp;
        scratch.idKeys[slot] = key;
        scratch.idVals[slot] = val;
        return val;
    }

    @Unique
    private static boolean worldflow$isEdgeCached(BetterNetherScratch scratch, int centerID,
                                                  int wx, int wy, int wz, int distance,
                                                  int sx, int sz, int stamp) {
        if (distance <= 0) {
            return false;
        }
        return centerID != worldflow$cachedBiomeId(scratch, wx + distance, wy, wz, sx, sz, stamp)
                || centerID != worldflow$cachedBiomeId(scratch, wx - distance, wy, wz, sx, sz, stamp)
                || centerID != worldflow$cachedBiomeId(scratch, wx, wy + distance, wz, sx, sz, stamp)
                || centerID != worldflow$cachedBiomeId(scratch, wx, wy - distance, wz, sx, sz, stamp)
                || centerID != worldflow$cachedBiomeId(scratch, wx, wy, wz + distance, sx, sz, stamp)
                || centerID != worldflow$cachedBiomeId(scratch, wx, wy, wz - distance, sx, sz, stamp);
    }

    @Unique
    private static void worldflow$fillBiomeArray(BetterNetherScratch scratch, int sx, int sz) {
        NetherBiome[][][] bio = scratch.bio;
        int stamp = scratch.nextStamp();
        for (int x = 0; x < 8; x++) {
            int wx = sx | (x << 1);
            for (int y = 0; y < 64; y++) {
                int wy = y << 1;
                for (int z = 0; z < 8; z++) {
                    int wz = sz | (z << 1);
                    int id = worldflow$cachedBiomeId(scratch, wx, wy, wz, sx, sz, stamp);
                    NetherBiome b = BiomeRegister.getBiomeID(id);
                    bio[x][y][z] = worldflow$isEdgeCached(scratch, id, wx, wy, wz, b.getEdgeSize(), sx, sz, stamp)
                            ? b.getEdge() : b.getSubBiome(wx, wy, wz);
                }
            }
        }
    }

    @Unique
    private static NetherBiome worldflow$getBiomeLocal(NetherBiome[][][] bio, int x, int y, int z, Random random) {
        int lx = (x + random.nextInt(2)) >> 1;
        if (lx > 7) lx = 7;
        int ly = (y + random.nextInt(2)) >> 1;
        if (ly > 63) ly = 63;
        int lz = (z + random.nextInt(2)) >> 1;
        if (lz > 7) lz = 7;
        return bio[lx][ly][lz];
    }

    /**
     * @author WorldFlow
     * @reason Run BetterNether chunk population lock-free across all Nether workers using
     *         thread-local scratch buffers, cached Worley lookups, and a RYOW-safe 2x2 chunk stencil.
     */
    @Overwrite
    public static void generate(World world, int cx, int cz, Random random) {
        if (world == null || world.isRemote) {
            return;
        }
        long t0 = System.nanoTime();
        BetterNetherMetrics.BN_CALLS.incrementAndGet();
        try {
            BetterNetherScratch scratch = worldflow$bnScratch.get();
            NetherBiome[][][] bio = scratch.bio;
            BlockPos.MutableBlockPos popPos = scratch.popPos;
            Random coordRand = scratch.coordRand;
            long seed = world.getSeed() ^ ((long) cx * 341873128712L + (long) cz * 132897987541L);
            coordRand.setSeed(seed);

            int sx = (cx << 4) | 8;
            int sz = (cz << 4) | 8;
            if (coordRand.nextFloat() < structueDensity) {
                BlockPos pos = new BlockPos(sx + coordRand.nextInt(8), 32 + coordRand.nextInt(88), sz + coordRand.nextInt(8));
                while (world.getBlockState(pos).getBlock() != Blocks.AIR && pos.getY() > 32) {
                    pos = pos.down();
                }
                pos = downRay(world, pos);
                if (pos != null) {
                    boolean terrain = true;
                    for (int y = 1; y < 8; y++) {
                        if (world.getBlockState(pos.up(y)).getBlock() != Blocks.AIR) {
                            terrain = false;
                            break;
                        }
                    }
                    long tw = System.nanoTime();
                    worldflow$bnStructLock.lock();
                    BetterNetherMetrics.BN_LOCK_WAIT_NANOS.addAndGet(System.nanoTime() - tw);
                    try {
                        if (terrain) {
                            if (globalStructuresLava != null && globalStructuresLava.length > 0
                                    && world.getBlockState(pos).getMaterial() == Material.LAVA) {
                                globalStructuresLava[coordRand.nextInt(globalStructuresLava.length)].generateLava(world, pos.up(), coordRand);
                            } else if (globalStructuresLand != null && globalStructuresLand.length > 0) {
                                globalStructuresLand[coordRand.nextInt(globalStructuresLand.length)].generateSurface(world, pos.up(), coordRand);
                            }
                        } else if (globalStructuresCave != null && globalStructuresCave.length > 0) {
                            globalStructuresCave[coordRand.nextInt(globalStructuresCave.length)].generateSubterrain(world, pos, coordRand);
                        }
                    } finally {
                        worldflow$bnStructLock.unlock();
                    }
                }
            }

            worldflow$fillBiomeArray(scratch, sx, sz);
            BetterNetherStencil stencil = new BetterNetherStencil(world, scratch.tmpPos, cx, cz);
            boolean hasCincinnasite = BlocksRegister.BLOCK_CINCINNASITE_ORE != Blocks.AIR;
            IBlockState cincinnasiteState = hasCincinnasite ? BlocksRegister.BLOCK_CINCINNASITE_ORE.getDefaultState() : null;
            float pDensity = plantDensity;

            for (int x = 0; x < 16; x++) {
                int wx = sx + x;
                for (int z = 0; z < 16; z++) {
                    int wz = sz + z;
                    for (int y = 5; y < 126; y++) {
                        IBlockState curState = stencil.get(wx, y, wz);
                        if (curState.isFullBlock()) {
                            NetherBiome biome = worldflow$getBiomeLocal(bio, x, y, z, random);
                            if (stencil.isAir(wx, y + 1, wz)) {
                                popPos.setPos(wx, y, wz);
                                biome.genSurfColumn(world, popPos, random);
                                if (random.nextFloat() <= pDensity) {
                                    biome.genFloorObjects(world, popPos, random);
                                }
                                stencil.refreshStaged();
                            } else if (stencil.isAir(wx, y - 1, wz)) {
                                if (random.nextFloat() <= pDensity) {
                                    popPos.setPos(wx, y, wz);
                                    biome.genCeilObjects(world, popPos, random);
                                    stencil.refreshStaged();
                                }
                            } else if (((x + y + z) & 1) == 0) {
                                boolean bNorth = stencil.isAir(wx, y, wz - 1);
                                boolean bSouth = stencil.isAir(wx, y, wz + 1);
                                boolean bEast = stencil.isAir(wx + 1, y, wz);
                                boolean bWest = stencil.isAir(wx - 1, y, wz);
                                if (bNorth || bSouth || bEast || bWest) {
                                    int ox = wx;
                                    int oz = wz;
                                    if (bNorth) {
                                        oz = wz - 1;
                                    } else if (bSouth) {
                                        oz = wz + 1;
                                    } else if (bEast) {
                                        ox = wx + 1;
                                    } else {
                                        ox = wx - 1;
                                    }
                                    if (stencil.isAir(ox, y + 1, oz) && stencil.isAir(ox, y - 1, oz)) {
                                        boolean didMutate = false;
                                        if (random.nextFloat() <= pDensity) {
                                            popPos.setPos(wx, y, wz);
                                            biome.genWallObjects(world, popPos, new BlockPos(ox, y, oz), random);
                                            didMutate = true;
                                        }
                                        if (y < 37 && curState.getBlock() instanceof BlockNetherBrick && random.nextInt(512) == 0) {
                                            popPos.setPos(wx, y, wz);
                                            wartCapGen.generate(world, popPos, random);
                                            didMutate = true;
                                        }
                                        if (didMutate) {
                                            stencil.refreshStaged();
                                        }
                                    }
                                }
                            }
                        }
                        if (hasCincinnasite && random.nextInt(1024) == 0) {
                            popPos.setPos(wx, y, wz);
                            spawnOre(cincinnasiteState, world, popPos, random);
                            stencil.refreshStaged();
                        }
                    }
                }
            }
        } finally {
            BetterNetherMetrics.BN_NANOS.addAndGet(System.nanoTime() - t0);
        }
    }

    /**
     * @author WorldFlow
     * @reason Use a RYOW-safe 2x2 {@link BetterNetherStencil} in {@code smoothChunk}
     *         (eliminating up to 24 {@code BlockPos} allocs and 14 {@code getBlockState} calls per block)
     *         and guard {@code cityManager.generate()} narrowly.
     */
    @Overwrite
    public static void smoothChunk(World world, int cx, int cz) {
        if (hasCleaningPass) {
            BetterNetherScratch scratch = worldflow$bnScratch.get();
            BetterNetherStencil stencil = new BetterNetherStencil(world, scratch.tmpPos, cx, cz);
            ArrayList<BlockPos> removeList = scratch.removeList;
            removeList.clear();
            int wx = (cx << 4) | 8;
            int wz = (cz << 4) | 8;
            for (int y = 32; y < 110; y++) {
                for (int x = 0; x < 16; x++) {
                    int bx = x + wx;
                    for (int z = 0; z < 16; z++) {
                        int bz = z + wz;
                        Block b = stencil.get(bx, y, bz).getBlock();
                        if (b == Blocks.AIR || !(b instanceof BlockNetherrack || b instanceof BlockSoulSand || b instanceof BlockGravel)) {
                            continue;
                        }
                        if ((stencil.isAir(bx, y, bz - 1) && stencil.isAir(bx, y, bz + 1))
                                || (stencil.isAir(bx + 1, y, bz) && stencil.isAir(bx - 1, y, bz))
                                || (stencil.isAir(bx, y + 1, bz) && stencil.isAir(bx, y - 1, bz))
                                || (stencil.isAir(bx + 1, y - 1, bz - 1) && stencil.isAir(bx - 1, y + 1, bz + 1))
                                || (stencil.isAir(bx + 1, y - 1, bz + 1) && stencil.isAir(bx - 1, y + 1, bz - 1))
                                || (stencil.isAir(bx - 1, y - 1, bz - 1) && stencil.isAir(bx + 1, y + 1, bz + 1))
                                || (stencil.isAir(bx - 1, y - 1, bz + 1) && stencil.isAir(bx + 1, y + 1, bz - 1))) {
                            removeList.add(new BlockPos(bx, y, bz));
                        }
                    }
                }
            }
            IBlockState air = state_air;
            for (int i = 0; i < removeList.size(); i++) {
                world.setBlockState(removeList.get(i), air);
            }
            removeList.clear();
        }
        if (cityManager != null) {
            long tw = System.nanoTime();
            worldflow$bnCityLock.lock();
            BetterNetherMetrics.BN_LOCK_WAIT_NANOS.addAndGet(System.nanoTime() - tw);
            try {
                cityManager.generate(world, cx, cz);
            } finally {
                worldflow$bnCityLock.unlock();
            }
        }
    }
}
