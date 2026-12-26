package com.cleanroommc.worldflow.mixin.bettercaves;

import com.cleanroommc.worldflow.pipeline.compat.bettercaves.BetterCavesScratch;

import com.yungnickyoung.minecraft.bettercaves.util.BetterCavesUtils;
import com.yungnickyoung.minecraft.bettercaves.world.carver.CarverUtils;
import net.minecraft.block.state.IBlockState;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.chunk.ChunkPrimer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;

/**
 * Eliminates duplicate world.getBiome() lookups and BlockSand/BlockStone withProperty() calls
 * in BetterCaves CarverUtils.digBlock.
 */
@Mixin(value = CarverUtils.class, remap = false)
public abstract class CarverUtilsMixin {

    /**
     * @author WorldFlow
     * @reason Reuse thread-local column biome (eliminates 2x getBiome per carved block) and cached IBlockState constants.
     */
    @Overwrite
    public static void digBlock(World world, ChunkPrimer primer, BlockPos blockPos,
                                IBlockState airBlockState, IBlockState liquidBlockState,
                                int liquidAltitude, boolean replaceGravel) {
        Biome biome = BetterCavesScratch.CURRENT_BIOME.get();
        if (biome == null) {
            biome = world.getBiome(blockPos);
        }
        int localX = BetterCavesUtils.getLocal(blockPos.getX());
        int localZ = BetterCavesUtils.getLocal(blockPos.getZ());
        int y = blockPos.getY();
        BetterCavesScratch.digBlockFast(world, primer, localX, y, localZ, biome,
                airBlockState, liquidBlockState, liquidAltitude, replaceGravel);
    }
}
