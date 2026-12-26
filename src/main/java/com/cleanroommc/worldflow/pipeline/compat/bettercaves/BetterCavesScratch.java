package com.cleanroommc.worldflow.pipeline.compat.bettercaves;

import net.minecraft.block.BlockSand;
import net.minecraft.block.BlockStone;
import net.minecraft.block.material.Material;
import net.minecraft.block.state.IBlockState;
import net.minecraft.init.Blocks;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.chunk.ChunkPrimer;
import net.minecraftforge.common.BiomeDictionary;

import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Standalone ThreadLocal scratch storage and cached constants for BetterCaves mixins.
 * Kept top-level to avoid synthetic Mixin constructor parameters.
 */
public final class BetterCavesScratch {

    public static final IBlockState AIR = Blocks.AIR.getDefaultState();
    public static final IBlockState WATER = Blocks.WATER.getDefaultState();
    public static final IBlockState SAND = Blocks.SAND.getDefaultState();
    public static final IBlockState RED_SAND = Blocks.SAND.getDefaultState().withProperty(BlockSand.VARIANT, BlockSand.EnumType.RED_SAND);
    public static final IBlockState SANDSTONE = Blocks.SANDSTONE.getDefaultState();
    public static final IBlockState RED_SANDSTONE = Blocks.RED_SANDSTONE.getDefaultState();
    public static final IBlockState GRAVEL = Blocks.GRAVEL.getDefaultState();
    public static final IBlockState ANDESITE = Blocks.STONE.getDefaultState().withProperty(BlockStone.VARIANT, BlockStone.EnumType.ANDESITE);
    public static final IBlockState BEDROCK = Blocks.BEDROCK.getDefaultState();
    public static final IBlockState LOG = Blocks.LOG.getDefaultState();
    public static final IBlockState LOG2 = Blocks.LOG2.getDefaultState();

    public static final EnumFacing[] HORIZONTALS = EnumFacing.Plane.HORIZONTAL.facings();

    public static final ThreadLocal<BlockPos.MutableBlockPos> MUTABLE_POS =
            ThreadLocal.withInitial(BlockPos.MutableBlockPos::new);
    public static final ThreadLocal<BlockPos.MutableBlockPos> MUTABLE_POS_2 =
            ThreadLocal.withInitial(BlockPos.MutableBlockPos::new);
    public static final ThreadLocal<Random> WATER_RAND =
            ThreadLocal.withInitial(Random::new);
    public static final ThreadLocal<float[]> THRESHOLDS =
            ThreadLocal.withInitial(() -> new float[256]);
    public static final ThreadLocal<Biome> CURRENT_BIOME = new ThreadLocal<>();

    /** Flat primitive cube buffer: [((x * 4 + z) * 256 + y) * numGens + g]. */
    public static final ThreadLocal<double[][]> CUBE_BUFFERS =
            ThreadLocal.withInitial(() -> new double[4][]);
    public static final ThreadLocal<double[]> ACTIVE_CUBE = new ThreadLocal<>();
    public static final ThreadLocal<int[]> ACTIVE_META =
            ThreadLocal.withInitial(() -> new int[3]); // [numGens, minY, maxY]

    private static final ConcurrentHashMap<Biome, Boolean> OCEAN_CACHE = new ConcurrentHashMap<>();

    public static boolean isOcean(Biome biome) {
        if (biome == null) return false;
        Boolean cached = OCEAN_CACHE.get(biome);
        if (cached != null) return cached.booleanValue();
        boolean result = BiomeDictionary.hasType(biome, BiomeDictionary.Type.OCEAN);
        OCEAN_CACHE.putIfAbsent(biome, Boolean.valueOf(result));
        return result;
    }

    public static double[] ensureCubeBuffer(int slot, int requiredLen) {
        double[][] slots = CUBE_BUFFERS.get();
        if (slot >= slots.length) {
            double[][] grown = new double[slot + 2][];
            System.arraycopy(slots, 0, grown, 0, slots.length);
            slots = grown;
            CUBE_BUFFERS.set(slots);
        }
        double[] buf = slots[slot];
        if (buf == null || buf.length < requiredLen) {
            buf = new double[requiredLen];
            slots[slot] = buf;
        }
        return buf;
    }

    public static float biomeDistanceFactorFast(World world, int x, int z, int radius, boolean wantOcean) {
        BlockPos.MutableBlockPos checkpos = MUTABLE_POS_2.get();
        for (int i = 1; i <= radius; i++) {
            for (int j = 0; j <= i; j++) {
                for (int d = 0; d < 4; d++) {
                    EnumFacing dir = HORIZONTALS[d];
                    EnumFacing cw = dir.rotateY();
                    checkpos.setPos(
                            x + dir.getXOffset() * i + cw.getXOffset() * j,
                            1,
                            z + dir.getZOffset() * i + cw.getZOffset() * j);
                    if (isOcean(world.getBiome(checkpos)) == wantOcean) {
                        return (float) (i + j) / (float) (2 * radius);
                    }
                    if (j == 0 || i == j) continue;
                    EnumFacing ccw = dir.rotateYCCW();
                    checkpos.setPos(
                            x + dir.getXOffset() * i + ccw.getXOffset() * j,
                            1,
                            z + dir.getZOffset() * i + ccw.getZOffset() * j);
                    if (isOcean(world.getBiome(checkpos)) == wantOcean) {
                        return (float) (i + j) / (float) (2 * radius);
                    }
                }
            }
        }
        return 1.0f;
    }

    public static boolean isWaterAdjacent(ChunkPrimer primer, int localX, int y, int localZ) {
        if (y < 255 && primer.getBlockState(localX, y + 1, localZ).getMaterial() == Material.WATER) return true;
        if (localX < 15 && primer.getBlockState(localX + 1, y, localZ).getMaterial() == Material.WATER) return true;
        if (localX > 0 && primer.getBlockState(localX - 1, y, localZ).getMaterial() == Material.WATER) return true;
        if (localZ < 15 && primer.getBlockState(localX, y, localZ + 1).getMaterial() == Material.WATER) return true;
        if (localZ > 0 && primer.getBlockState(localX, y, localZ - 1).getMaterial() == Material.WATER) return true;
        return false;
    }

    public static void digBlockFast(World world, ChunkPrimer primer, int localX, int y, int localZ,
                                    Biome biome, IBlockState airBlockState, IBlockState liquidBlockState,
                                    int liquidAltitude, boolean replaceGravel) {
        IBlockState blockState = primer.getBlockState(localX, y, localZ);
        IBlockState blockStateAbove = primer.getBlockState(localX, y + 1, localZ);
        net.minecraft.block.Block block = blockState.getBlock();
        boolean canReplace = false;
        if (block != Blocks.LEAVES && block != Blocks.LEAVES2 && block != Blocks.LOG && block != Blocks.LOG2
                && blockStateAbove != LOG && blockStateAbove != LOG2 && blockState != BEDROCK) {
            if (blockState.getMaterial() == Material.ROCK
                    || block == Blocks.STONE || block == Blocks.DIRT || block == Blocks.GRASS
                    || block == Blocks.HARDENED_CLAY || block == Blocks.STAINED_HARDENED_CLAY
                    || block == Blocks.SANDSTONE || block == Blocks.RED_SANDSTONE
                    || block == Blocks.MYCELIUM || block == Blocks.SNOW_LAYER) {
                canReplace = true;
            } else if ((block == Blocks.SAND || block == Blocks.GRAVEL)
                    && blockStateAbove.getMaterial() != Material.WATER) {
                canReplace = true;
            }
        }
        if (canReplace || block == biome.topBlock.getBlock() || block == biome.fillerBlock.getBlock()) {
            if (airBlockState == AIR && y <= liquidAltitude) {
                if (liquidBlockState != null) {
                    primer.setBlockState(localX, y, localZ, liquidBlockState);
                }
            } else {
                if (airBlockState == AIR && isWaterAdjacent(primer, localX, y, localZ)) {
                    return;
                }
                if (blockState == biome.topBlock && y > 0) {
                    IBlockState below = primer.getBlockState(localX, y - 1, localZ);
                    net.minecraft.block.Block bb = below.getBlock();
                    if (bb != Blocks.LEAVES && bb != Blocks.LEAVES2 && bb != Blocks.LOG && bb != Blocks.LOG2 && below != BEDROCK
                            && (below.getMaterial() == Material.ROCK || bb == Blocks.STONE || bb == Blocks.DIRT
                            || bb == Blocks.GRASS || bb == Blocks.HARDENED_CLAY || bb == Blocks.STAINED_HARDENED_CLAY
                            || bb == Blocks.SANDSTONE || bb == Blocks.RED_SANDSTONE || bb == Blocks.MYCELIUM
                            || bb == Blocks.SNOW_LAYER || bb == Blocks.SAND || bb == Blocks.GRAVEL)) {
                        primer.setBlockState(localX, y - 1, localZ, biome.topBlock);
                    }
                }
                if (blockStateAbove == SAND) {
                    primer.setBlockState(localX, y + 1, localZ, SANDSTONE);
                } else if (blockStateAbove == RED_SAND) {
                    primer.setBlockState(localX, y + 1, localZ, RED_SANDSTONE);
                }
                if (replaceGravel && blockStateAbove == GRAVEL) {
                    primer.setBlockState(localX, y + 1, localZ, ANDESITE);
                }
                primer.setBlockState(localX, y, localZ, airBlockState);
            }
        }
    }

    private BetterCavesScratch() {
    }
}
