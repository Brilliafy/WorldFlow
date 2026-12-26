package com.cleanroommc.worldflow.mixin.bettercaves;

import com.cleanroommc.worldflow.pipeline.compat.bettercaves.BetterCavesScratch;

import com.yungnickyoung.minecraft.bettercaves.noise.FastNoise;
import com.yungnickyoung.minecraft.bettercaves.world.WaterRegionController;
import net.minecraft.block.state.IBlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

import java.util.Random;

/**
 * Fixes shared-Random thread-safety bug in WaterRegionController and removes
 * 256 BlockPos allocations per chunk.
 */
@Mixin(value = WaterRegionController.class, remap = false)
public abstract class WaterRegionControllerMixin {

    @Shadow private FastNoise waterRegionController;
    @Shadow private long worldSeed;
    @Shadow private IBlockState lavaBlock;
    @Shadow private IBlockState waterBlock;
    @Shadow private float waterRegionThreshold;

    /**
     * @author WorldFlow
     * @reason Use ThreadLocal Random (fixes data race) and avoid 256 BlockPos allocations per chunk.
     */
    @Overwrite
    public IBlockState[][] getLiquidBlocksForChunk(int chunkX, int chunkZ) {
        Random rand = BetterCavesScratch.WATER_RAND.get();
        rand.setSeed(this.worldSeed ^ (long) chunkX ^ (long) chunkZ);
        IBlockState[][] blocks = new IBlockState[16][16];
        IBlockState lava = this.lavaBlock;
        IBlockState water = this.waterBlock;
        float threshold = this.waterRegionThreshold;
        int baseX = chunkX << 4;
        int baseZ = chunkZ << 4;
        if (threshold <= -1.0f) {
            for (int x = 0; x < 16; x++) {
                IBlockState[] col = blocks[x];
                for (int z = 0; z < 16; z++) {
                    col[z] = lava;
                }
            }
            return blocks;
        }
        FastNoise noise = this.waterRegionController;
        for (int x = 0; x < 16; x++) {
            int realX = baseX + x;
            IBlockState[] col = blocks[x];
            for (int z = 0; z < 16; z++) {
                float waterRegionNoise = noise.GetNoise(realX, baseZ + z);
                float randOffset = rand.nextFloat() * 0.01f + 0.04f;
                if (waterRegionNoise < threshold - randOffset) {
                    col[z] = water;
                } else if (waterRegionNoise < threshold + randOffset) {
                    col[z] = null;
                } else {
                    col[z] = lava;
                }
            }
        }
        return blocks;
    }
}
