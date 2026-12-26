package com.cleanroommc.worldflow.mixin.betternether;

import net.minecraft.util.math.BlockPos;
import net.minecraft.world.gen.NoiseGeneratorOctaves;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import paulevs.betternether.biomes.NetherBiome;

/**
 * Reuses a thread-local {@code double[1]} scratch array in {@code NetherBiome.getFeatureNoise}
 * instead of allocating a fresh array on every surface/plant check.
 */
@Mixin(value = NetherBiome.class, remap = false)
public abstract class NetherBiomeMixin {

    @Shadow static NoiseGeneratorOctaves featureScatter;

    @Unique
    private static final ThreadLocal<double[]> WORLDFLOW_NOISE_BUF = ThreadLocal.withInitial(() -> new double[1]);

    /**
     * @author WorldFlow
     * @reason Reuse thread-local double[1] buffer instead of allocating per call.
     */
    @Overwrite
    protected double getFeatureNoise(BlockPos pos) {
        double[] value = WORLDFLOW_NOISE_BUF.get();
        featureScatter.generateNoiseOctaves(value, pos.getX(), pos.getZ(), 1, 1, 0.1, 0.1, 1.0);
        return value[0];
    }
}
