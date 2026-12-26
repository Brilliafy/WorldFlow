package com.cleanroommc.worldflow.pipeline.compat.bettercaves;

/**
 * Duck interface for zero-alloc column carving on BetterCaves CavernCarver.
 */
public interface FastCavernCarverAccess {
    FastNoiseGenAccess wf$getFastNoiseGen();
    void wf$carveColumnFast(net.minecraft.world.chunk.ChunkPrimer primer, int localX, int localZ,
                            int topY, float smoothAmp, net.minecraft.world.biome.Biome biome,
                            double[] cube, int colOffset, int minHeight, int numGens,
                            net.minecraft.block.state.IBlockState liquidBlock, boolean flooded);
}
