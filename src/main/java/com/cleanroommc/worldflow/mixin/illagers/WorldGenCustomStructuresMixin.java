package com.cleanroommc.worldflow.mixin.illagers;

import com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView;
import com.litewolf101.utils.IllagersPlusConfig;
import com.litewolf101.world.WorldGenCustomStructures;
import net.minecraft.block.Block;
import net.minecraft.init.Biomes;
import net.minecraft.init.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.World;
import net.minecraft.world.WorldType;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.IChunkProvider;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;
import net.minecraft.world.gen.IChunkGenerator;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

import java.util.Random;

/**
 * Eliminates IllagersPlus's 8x per-chunk {@code calculateGenerationHeight} (up to 1,500+
 * {@code BlockPos} allocs / {@code getBlockState} calls per Overworld chunk) and
 * {@code new ArrayList(Arrays.asList(...))} churn by checking {@code WorldType.FLAT} and the
 * single chunk biome class ONCE before dispatching, and scanning height directly from
 * {@link ExtendedBlockStorage}. Preserves exact RNG consumption and world output.
 */
@Mixin(value = WorldGenCustomStructures.class, remap = false)
public abstract class WorldGenCustomStructuresMixin {

    @Shadow
    private void generateIllagerTower(World world, Random random, int chunkX, int chunkZ, int chance, Block topBlock, Class<?>... classes) {
        throw new AssertionError();
    }

    @Shadow
    private void generateIllagerCentre(World world, Random random, int chunkX, int chunkZ, int chance, Block topBlock, Class<?>... classes) {
        throw new AssertionError();
    }

    @Shadow
    private void generateIllagerArcherTower(World world, Random random, int chunkX, int chunkZ, int chance, Block topBlock, Class<?>... classes) {
        throw new AssertionError();
    }

    /**
     * @author WorldFlow
     * @reason Pre-check dimension, WorldType.FLAT, and biome class once per chunk instead of 8x.
     */
    @Overwrite
    public void generate(Random random, int chunkX, int chunkZ, World world, IChunkGenerator chunkGenerator, IChunkProvider chunkProvider) {
        if (world.provider.getDimension() != 0 || world.getWorldType() == WorldType.FLAT) {
            return;
        }
        int x = chunkX << 4;
        int z = chunkZ << 4;
        Class<?> biomeCls = world.provider.getBiomeForCoords(new BlockPos(x, 0, z)).getClass();
        if (biomeCls == Biomes.PLAINS.getBiomeClass()) {
            this.generateIllagerTower(world, random, chunkX, chunkZ, IllagersPlusConfig.illager_tower_freq, Blocks.GRASS, biomeCls);
            this.generateIllagerCentre(world, random, chunkX, chunkZ, IllagersPlusConfig.illager_centre_freq, Blocks.GRASS, biomeCls);
            this.generateIllagerArcherTower(world, random, chunkX, chunkZ, IllagersPlusConfig.illager_archer_tower_freq, Blocks.GRASS, biomeCls);
        } else if (biomeCls == Biomes.ROOFED_FOREST.getBiomeClass()) {
            this.generateIllagerTower(world, random, chunkX, chunkZ, IllagersPlusConfig.illager_tower_freq, Blocks.GRASS, biomeCls);
        } else if (biomeCls == Biomes.FOREST.getBiomeClass()) {
            this.generateIllagerArcherTower(world, random, chunkX, chunkZ, IllagersPlusConfig.illager_archer_tower_freq, Blocks.GRASS, biomeCls);
        } else if (biomeCls == Biomes.SAVANNA.getBiomeClass()) {
            this.generateIllagerArcherTower(world, random, chunkX, chunkZ, IllagersPlusConfig.illager_archer_tower_freq, Blocks.GRASS, biomeCls);
        } else if (biomeCls == Biomes.TAIGA.getBiomeClass()) {
            this.generateIllagerArcherTower(world, random, chunkX, chunkZ, IllagersPlusConfig.illager_archer_tower_freq, Blocks.GRASS, biomeCls);
        } else if (biomeCls == Biomes.DESERT.getBiomeClass()) {
            this.generateIllagerArcherTower(world, random, chunkX, chunkZ, IllagersPlusConfig.illager_archer_tower_freq, Blocks.SAND, biomeCls);
        }
    }

    /**
     * @author WorldFlow
     * @reason Eliminate up to 191 BlockPos allocations per call via direct ExtendedBlockStorage scan.
     */
    @Overwrite
    private static int calculateGenerationHeight(World world, int x, int z, Block topBlock) {
        int y = world.getHeight();
        int minY = world.getSeaLevel() + 1;
        int ccx = x >> 4;
        int ccz = z >> 4;
        Chunk ch = world.getChunkProvider().getLoadedChunk(ccx, ccz);
        boolean useDirect = ch != null && !ThreadLocalWorldView.hasStagedOverlayForChunk(ccx, ccz);
        if (useDirect) {
            ExtendedBlockStorage[] secs = ch.getBlockStorageArray();
            int lx = x & 15;
            int lz = z & 15;
            while (y-- >= minY) {
                if (y < 0 || y >= 256) {
                    continue;
                }
                ExtendedBlockStorage sec = secs[y >> 4];
                Block block = (sec != null && sec != Chunk.NULL_BLOCK_STORAGE)
                        ? sec.get(lx, y & 15, lz).getBlock() : Blocks.AIR;
                if (block == topBlock) {
                    return y;
                }
            }
            return y;
        }
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();
        while (y-- >= minY) {
            mpos.setPos(x, y, z);
            if (world.getBlockState(mpos).getBlock() == topBlock) {
                return y;
            }
        }
        return y;
    }
}
