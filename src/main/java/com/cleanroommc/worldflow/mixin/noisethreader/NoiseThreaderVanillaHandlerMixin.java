package com.cleanroommc.worldflow.mixin.noisethreader;

import net.minecraft.world.gen.NoiseGeneratorOctaves;
import noisethreader.handlers.VanillaNoiseHandler;
import noisethreader.util.INoiseGeneratorOctaves;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;

/**
 * Eliminates NoiseThreader's {@code IntStream.parallel()} + shared {@code finalNoiseArray}
 * data race in {@link VanillaNoiseHandler}. Runs octaves inline on the calling WorldFlow worker.
 */
@Mixin(value = VanillaNoiseHandler.class, remap = false)
public abstract class NoiseThreaderVanillaHandlerMixin {

    /**
     * @author WorldFlow
     * @reason Shared mutable finalNoiseArray races under concurrent chunk generation and
     *         nested commonPool parallelism oversubscribes CPU workers.
     */
    @Overwrite(remap = false)
    public double[] generateVanillaNoiseOctaves(NoiseGeneratorOctaves noiseGeneratorOctaves,
                                                double[] noiseArray, int xOffset, int yOffset, int zOffset,
                                                int xSize, int ySize, int zSize,
                                                double xScale, double yScale, double zScale,
                                                int octaves, int octaveSplitSize, int octaveSplitAmount) {
        return ((INoiseGeneratorOctaves) noiseGeneratorOctaves).noisethreader$generateNoiseOctavesVanilla(
                noiseArray, xOffset, yOffset, zOffset, xSize, ySize, zSize, xScale, yScale, zScale);
    }
}
