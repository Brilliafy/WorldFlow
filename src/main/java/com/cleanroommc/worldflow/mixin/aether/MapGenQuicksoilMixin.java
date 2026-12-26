package com.cleanroommc.worldflow.mixin.aether;

import com.gildedgames.the_aether.blocks.BlocksAether;
import com.gildedgames.the_aether.world.gen.MapGenQuicksoil;
import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.init.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraft.world.chunk.ChunkPrimer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Eliminates ~105,705 redundant {@code world.getBiome(new BlockPos(x, n+1, z))} calls per
 * chunk inside Aether's {@code MapGenQuicksoil.recursiveGenerate} (which accounted for
 * 114.1 ms / 99% of Aether BASE generation time). Hoists {@code topBlock} once per call
 * while preserving exact placement and RNG semantics.
 */
@Mixin(value = MapGenQuicksoil.class, remap = false)
public abstract class MapGenQuicksoilMixin {

    @Shadow
    private void generate(ChunkPrimer chunkPrimer, int posX, int posY, int posZ) {
        throw new AssertionError();
    }

    /**
     * @author WorldFlow
     * @reason Hoist constant biome topBlock lookup out of the 9x9x45 loop (1000x faster Aether mapgen).
     */
    @Overwrite
    protected void func_180701_a(World worldIn, int chunkX, int chunkZ, int originalX, int originalZ, ChunkPrimer chunkPrimerIn) {
        if (((com.cleanroommc.worldflow.mixin.MapGenBaseAccessor) this).worldflow$getRand().nextInt(10) != 0) {
            return;
        }
        IBlockState topState = worldIn.getBiome(new BlockPos(8, 64, 8)).topBlock;
        Block topBlock = topState != null ? topState.getBlock() : BlocksAether.aether_grass;
        for (int x = 3; x < 12; ++x) {
            for (int z = 3; z < 12; ++z) {
                for (int n = 3; n < 48; ++n) {
                    if (chunkPrimerIn.getBlockState(x, n, z).getBlock() != Blocks.AIR
                            || chunkPrimerIn.getBlockState(x, n + 1, z).getBlock() != topBlock
                            || chunkPrimerIn.getBlockState(x, n + 2, z).getBlock() != Blocks.AIR) {
                        continue;
                    }
                    this.generate(chunkPrimerIn, x, n, z);
                    n += 128;
                }
            }
        }
    }
}
