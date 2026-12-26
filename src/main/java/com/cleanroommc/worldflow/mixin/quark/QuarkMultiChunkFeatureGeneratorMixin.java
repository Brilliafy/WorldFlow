package com.cleanroommc.worldflow.mixin.quark;

import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import vazkii.quark.world.world.MultiChunkFeatureGenerator;

import java.util.Random;

/**
 * Reuses thread-local {@link Random} instances inside {@code MultiChunkFeatureGenerator.generate}
 * instead of allocating a fresh {@code new Random(chunkSeed)} for every chunk in the
 * {@code (2*chunkRadius+1)^2} neighborhood across all 5 Quark stone generators.
 */
@Mixin(value = MultiChunkFeatureGenerator.class, remap = false)
public abstract class QuarkMultiChunkFeatureGeneratorMixin {

    @Shadow public abstract boolean canGenerate(World world);
    @Shadow public abstract int getFeatureRadius();
    @Shadow public abstract long modifyWorldSeed(long seed);
    @Shadow public abstract BlockPos[] getSourcesInChunk(Random random, int chunkX, int chunkZ);
    @Shadow public abstract boolean isSourceValid(World world, BlockPos pos);
    @Shadow public abstract void generateChunkPart(BlockPos src, Random random, int chunkX, int chunkZ, World world);

    @Unique
    private static final ThreadLocal<Random> WORLDFLOW_CHUNK_RAND = ThreadLocal.withInitial(Random::new);

    /**
     * @author WorldFlow
     * @reason Reuse thread-local Random instead of allocating (2*r+1)^2 Randoms per stone generator per chunk.
     */
    @Overwrite
    public void generate(int chunkX, int chunkZ, World world) {
        if (!this.canGenerate(world)) {
            return;
        }
        int radius = this.getFeatureRadius();
        int chunkRadius = (int) Math.ceil((double) radius / 16.0);
        long worldSeed = this.modifyWorldSeed(world.getSeed());
        Random rand = WORLDFLOW_CHUNK_RAND.get();
        rand.setSeed(worldSeed);
        long xSeed = rand.nextLong() >> 3;
        long zSeed = rand.nextLong() >> 3;
        for (int x = chunkX - chunkRadius; x <= chunkX + chunkRadius; x++) {
            long xPart = xSeed * (long) x;
            for (int z = chunkZ - chunkRadius; z <= chunkZ + chunkRadius; z++) {
                rand.setSeed((xPart + zSeed * (long) z) ^ worldSeed);
                BlockPos[] sources = this.getSourcesInChunk(rand, x, z);
                for (int i = 0; i < sources.length; i++) {
                    BlockPos source = sources[i];
                    if (source != null && this.isSourceValid(world, source)) {
                        this.generateChunkPart(source, rand, chunkX, chunkZ, world);
                    }
                }
            }
        }
    }
}
