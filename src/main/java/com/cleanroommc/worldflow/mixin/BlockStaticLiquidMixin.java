package com.cleanroommc.worldflow.mixin;

import com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView;
import net.minecraft.block.BlockStaticLiquid;
import net.minecraft.block.state.IBlockState;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Prevents server-tick {@code BlockStaticLiquid.updateLiquid} border transitions from
 * probing unloaded/in-flight neighbor chunks and forcing synchronous vanilla {@code provideChunk} overrides.
 */
@Mixin(BlockStaticLiquid.class)
public abstract class BlockStaticLiquidMixin {

    @Inject(method = "updateLiquid", at = @At("HEAD"), cancellable = true)
    private void worldflow$guardUpdateUnloaded(World worldIn, BlockPos pos, IBlockState state, CallbackInfo ci) {
        if (worldIn != null && !worldIn.isRemote && !ThreadLocalWorldView.isGenerating()) {
            int bx = pos.getX();
            int by = pos.getY();
            int bz = pos.getZ();
            int lx = bx & 15;
            int lz = bz & 15;
            if ((lx == 0 && !worldIn.isBlockLoaded(new BlockPos(bx - 1, by, bz)))
                    || (lx == 15 && !worldIn.isBlockLoaded(new BlockPos(bx + 1, by, bz)))
                    || (lz == 0 && !worldIn.isBlockLoaded(new BlockPos(bx, by, bz - 1)))
                    || (lz == 15 && !worldIn.isBlockLoaded(new BlockPos(bx, by, bz + 1)))) {
                ci.cancel();
            }
        }
    }
}
