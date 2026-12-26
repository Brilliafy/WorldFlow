package com.cleanroommc.worldflow.mixin;

import com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView;
import net.minecraft.block.BlockLiquid;
import net.minecraft.block.state.IBlockState;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Prevents server-tick {@code BlockLiquid.checkForMixing} face checks from probing
 * unloaded/in-flight neighbor chunks and forcing synchronous vanilla {@code provideChunk} overrides.
 */
@Mixin(BlockLiquid.class)
public abstract class BlockLiquidMixin {

    @Inject(method = "checkForMixing", at = @At("HEAD"), cancellable = true)
    private void worldflow$guardMixingUnloaded(World worldIn, BlockPos pos, IBlockState state,
            CallbackInfoReturnable<Boolean> cir) {
        if (worldIn != null && !worldIn.isRemote && !ThreadLocalWorldView.isGenerating()) {
            int bx = pos.getX();
            int bz = pos.getZ();
            int cx = bx >> 4;
            int cz = bz >> 4;
            int lx = bx & 15;
            int lz = bz & 15;
            if (lx != 0 && lx != 15 && lz != 0 && lz != 15) {
                return;
            }
            net.minecraft.world.chunk.IChunkProvider cp = worldIn.getChunkProvider();
            if ((lx == 0 && cp.getLoadedChunk(cx - 1, cz) == null)
                    || (lx == 15 && cp.getLoadedChunk(cx + 1, cz) == null)
                    || (lz == 0 && cp.getLoadedChunk(cx, cz - 1) == null)
                    || (lz == 15 && cp.getLoadedChunk(cx, cz + 1) == null)) {
                cir.setReturnValue(Boolean.FALSE);
            }
        }
    }
}
