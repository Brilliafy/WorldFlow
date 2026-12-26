package com.cleanroommc.worldflow.pipeline.compat.bettercaves;

/**
 * Duck interface exposing zero-alloc primitive noise cube sampling on BetterCaves NoiseGen.
 */
public interface FastNoiseGenAccess {
    int wf$getNumGenerators();
    double[] wf$fillNoiseCube(int slot, int startX, int startZ, int subChunkSize, int minHeight, int maxHeight);
}
