package com.cleanroommc.worldflow.mixin.nc;

import nc.config.NCConfig;
import nc.worldgen.ore.OreGenerator;
import net.minecraft.world.World;
import net.minecraft.world.chunk.IChunkProvider;
import net.minecraft.world.gen.IChunkGenerator;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

import java.util.Random;

/**
 * Replaces NuclearCraft's per-chunk {@code new ArrayList<Integer>()} + int boxing in
 * {@link OreGenerator#generate} with a zero-allocation primitive {@code int[]} scan.
 */
@Mixin(value = OreGenerator.class, remap = false)
public abstract class OreGeneratorMixin {

    @Shadow
    private void generateOres(Random random, int chunkX, int chunkZ, World world,
                              IChunkGenerator chunkGenerator, IChunkProvider chunkProvider) {
        throw new AssertionError();
    }

    /**
     * @author WorldFlow
     * @reason Direct int[] scan instead of allocating and boxing ArrayList<Integer> every chunk.
     */
    @Overwrite
    public void generate(Random random, int chunkX, int chunkZ, World world,
                         IChunkGenerator chunkGenerator, IChunkProvider chunkProvider) {
        int dim = world.provider.getDimension();
        int[] dims = NCConfig.ore_dims;
        boolean found = false;
        if (dims != null) {
            for (int i = 0; i < dims.length; i++) {
                if (dims[i] == dim) {
                    found = true;
                    break;
                }
            }
        }
        if (found != NCConfig.ore_dims_list_type) {
            this.generateOres(random, chunkX, chunkZ, world, chunkGenerator, chunkProvider);
        }
    }
}
