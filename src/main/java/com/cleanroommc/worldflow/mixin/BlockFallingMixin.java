package com.cleanroommc.worldflow.mixin;

import com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView;
import net.minecraft.block.BlockFalling;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Prevents server-tick falling block updates at chunk borders from probing unloaded or
 * in-flight neighbor chunks (top remaining superseded caller: 23 calls in trace 212742).
 */
@Mixin(BlockFalling.class)
public abstract class BlockFallingMixin {

    @Inject(method = "checkFallable", at = @At("HEAD"), cancellable = true)
    private void worldflow$guardCheckFallableUnloaded(World worldIn, BlockPos pos, CallbackInfo ci) {
        if (worldIn != null
                && !worldIn.isRemote
                && !ThreadLocalWorldView.isGenerating()
                && !worldIn.isAreaLoaded(pos, 1)) {
            ci.cancel();
        }
    }
}
