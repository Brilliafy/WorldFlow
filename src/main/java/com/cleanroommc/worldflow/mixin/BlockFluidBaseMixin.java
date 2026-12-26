package com.cleanroommc.worldflow.mixin;

import net.minecraft.util.math.BlockPos;
import net.minecraft.world.IBlockAccess;
import net.minecraft.world.World;
import net.minecraftforge.fluids.BlockFluidBase;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Prevents server-tick fluid checks from probing unloaded/in-flight neighbor chunks
 * and forcing synchronous vanilla {@code provideChunk} overrides.
 */
@Mixin(value = BlockFluidBase.class, remap = false)
public abstract class BlockFluidBaseMixin {

    @Inject(method = "canDisplace", at = @At("HEAD"), cancellable = true, remap = false)
    private void worldflow$guardCanDisplaceUnloaded(IBlockAccess world, BlockPos pos, CallbackInfoReturnable<Boolean> cir) {
        if (world instanceof World) {
            World w = (World) world;
            if (!w.isRemote
                    && !com.cleanroommc.worldflow.pipeline.isolation.ThreadLocalWorldView.isGenerating()
                    && !w.isBlockLoaded(pos)) {
                cir.setReturnValue(false);
            }
        }
    }
}
