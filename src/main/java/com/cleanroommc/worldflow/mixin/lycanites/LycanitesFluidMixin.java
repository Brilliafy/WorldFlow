package com.cleanroommc.worldflow.mixin.lycanites;

import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Prevents Lycanites fluid blocks on the server tick thread from probing unloaded/in-flight
 * neighbor chunks and forcing synchronous vanilla {@code provideChunk} overrides.
 */
@Mixin(targets = {
        "com.lycanitesmobs.core.block.fluid.BlockFluidOoze",
        "com.lycanitesmobs.core.block.fluid.BlockFluidPoison",
        "com.lycanitesmobs.core.block.fluid.BlockFluidAcid"
}, remap = false)
public abstract class LycanitesFluidMixin {

    @Inject(method = "displaceIfPossible", at = @At("HEAD"), cancellable = true, remap = false)
    private void worldflow$guardDisplaceUnloaded(World world, BlockPos pos, CallbackInfoReturnable<Boolean> cir) {
        if (world != null
                && !world.isRemote
                && !com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView.isGenerating()
                && !world.isBlockLoaded(pos)) {
            cir.setReturnValue(false);
        }
    }
}
