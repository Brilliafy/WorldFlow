package com.cleanroommc.worldflow.mixin;

import com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView;
import net.minecraft.block.BlockDynamicLiquid;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Prevents server-tick dynamic liquid slope checks from probing unloaded/in-flight
 * neighbor chunks and forcing synchronous vanilla {@code provideChunk} overrides.
 */
@Mixin(BlockDynamicLiquid.class)
public abstract class BlockDynamicLiquidMixin {

    @Inject(method = "getSlopeDistance", at = @At("HEAD"), cancellable = true)
    private void worldflow$guardSlopeUnloaded(World worldIn, BlockPos pos, int distance, EnumFacing calculateFlowCost,
            CallbackInfoReturnable<Integer> cir) {
        if (worldIn != null
                && !worldIn.isRemote
                && !ThreadLocalWorldView.isGenerating()) {
            int bx = pos.getX();
            int bz = pos.getZ();
            int cx = bx >> 4;
            int cz = bz >> 4;
            net.minecraft.world.chunk.IChunkProvider cp = worldIn.getChunkProvider();
            if (cp.getLoadedChunk(cx, cz) == null) {
                cir.setReturnValue(1000);
                return;
            }
            int lx = bx & 15;
            int lz = bz & 15;
            if ((lx == 0 && cp.getLoadedChunk(cx - 1, cz) == null)
                    || (lx == 15 && cp.getLoadedChunk(cx + 1, cz) == null)
                    || (lz == 0 && cp.getLoadedChunk(cx, cz - 1) == null)
                    || (lz == 15 && cp.getLoadedChunk(cx, cz + 1) == null)) {
                cir.setReturnValue(1000);
            }
        }
    }
}
