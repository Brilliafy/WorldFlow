package com.cleanroommc.worldflow.mixin.noisethreader;

import com.pg85.otg.generator.noise.NoiseGeneratorPerlinOctaves;
import noisethreader.handlers.OTGNoiseHandler;
import noisethreader.util.INoiseGeneratorPerlinOctaves;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;

/**
 * Eliminates NoiseThreader's {@code IntStream.parallel()} + shared {@code finalNoiseArray}
 * data race in {@link OTGNoiseHandler}. Runs octaves inline on the calling WorldFlow worker.
 */
@Mixin(value = OTGNoiseHandler.class, remap = false)
public abstract class NoiseThreaderOTGHandlerMixin {

    /**
     * @author WorldFlow
     * @reason Shared mutable finalNoiseArray races under concurrent chunk generation and
     *         nested commonPool parallelism oversubscribes CPU workers.
     */
    @Overwrite(remap = false)
    public double[] generateOTGNoiseOctaves(NoiseGeneratorPerlinOctaves noiseGeneratorPerlinOctaves,
                                            double[] noiseArray, int xOffset, int yOffset, int zOffset,
                                            int xSize, int ySize, int zSize,
                                            double xScale, double yScale, double zScale,
                                            int octaves, int octaveSplitSize, int octaveSplitAmount) {
        return ((INoiseGeneratorPerlinOctaves) noiseGeneratorPerlinOctaves).noisethreader$generateNoiseOctavesOTG(
                noiseArray, xOffset, yOffset, zOffset, xSize, ySize, zSize, xScale, yScale, zScale);
    }
}
